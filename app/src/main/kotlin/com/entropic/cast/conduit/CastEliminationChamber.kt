package com.entropic.cast.conduit

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Structured Sight Gate / visual feedback markers aligned with Spec §6 and the
 * simplified 3-button Home feedback sheet (Black screen / Loading / Casting).
 */
enum class VisualFeedback(val wireName: String, val attributionSlots: List<CastSlot>) {
    CRISP("PICTURE", emptyList()),
    LOADING("LOADING", listOf(CastSlot.PACK, CastSlot.SEND, CastSlot.VIDEO, CastSlot.TALK)),
    NO_DISPLAY("NO_DISPLAY", listOf(CastSlot.TALK, CastSlot.SURFACE, CastSlot.TRUST)),
    BLACK_SCREEN("BLACK", listOf(CastSlot.PACK, CastSlot.VIDEO, CastSlot.SEND, CastSlot.TALK)),
    SMEARED("SMEARED", listOf(CastSlot.VIDEO, CastSlot.SEND)),
    LAG("LAG", listOf(CastSlot.PACK, CastSlot.SEND, CastSlot.SUSTAIN)),
    FROZEN("FROZEN", listOf(CastSlot.SUSTAIN, CastSlot.SEND, CastSlot.VIDEO)),
    BUFFERING("BUFFERING", listOf(CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND, CastSlot.LINK)),
    ERROR("ERROR", listOf(CastSlot.TALK, CastSlot.SURFACE, CastSlot.PACK, CastSlot.VIDEO, CastSlot.SEND));

    companion object {
        fun fromMarkerState(stateName: String): VisualFeedback? = when (stateName.trim().uppercase(Locale.ROOT)) {
            "PICTURE", "CRISP", "CASTING" -> CRISP
            "LOADING" -> LOADING
            "NO_DISPLAY" -> NO_DISPLAY
            "BLACK", "BLACK_SCREEN" -> BLACK_SCREEN
            "SMEARED" -> SMEARED
            "LAG" -> LAG
            "FROZEN" -> FROZEN
            "BUFFERING" -> BUFFERING
            "ERROR" -> ERROR
            else -> null
        }
    }
}

data class QuarantineEntry(
    val slot: CastSlot,
    val recipeId: String,
    val reason: String,
    val feedback: String,
    val recordedAtMs: Long,
    /**
     * M-7(a): TTL anchor for `self_heal:*`-sourced quarantines (24 h, [CastEliminationChamber.SELF_HEAL_QUARANTINE_TTL_MS]).
     * 0 = unknown (legacy persisted JSON predating the field): the clock starts at the FIRST
     * load, which backfills "now" and persists it. Explicit user/feedback eliminations carry
     * the field too but are NEVER TTL-lifted — they stay permanent.
     */
    val quarantinedAtMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("slot", slot.name)
        put("recipe_id", recipeId)
        put("reason", reason)
        put("feedback", feedback)
        put("recorded_at_ms", recordedAtMs)
        put("quarantined_at_ms", quarantinedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): QuarantineEntry? {
            val slot = CastSlot.fromName(o.optString("slot")) ?: return null
            val id = o.optString("recipe_id")
            if (id.isBlank()) return null
            return QuarantineEntry(
                slot = slot,
                recipeId = id,
                reason = o.optString("reason", ""),
                feedback = o.optString("feedback", ""),
                recordedAtMs = o.optLong("recorded_at_ms", 0L),
                // Deliberately NOT defaulted to recordedAtMs: legacy self-heal quarantines
                // must get a fresh 24 h window (clock starts at first load), not expire
                // immediately from a months-old recordedAtMs.
                quarantinedAtMs = o.optLong("quarantined_at_ms", 0L)
            )
        }
    }
}

data class TransientEvent(
    val reason: String,
    val detail: String,
    val atMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("reason", reason)
        put("detail", detail)
        put("at_ms", atMs)
    }

    companion object {
        fun fromJson(o: JSONObject): TransientEvent = TransientEvent(
            reason = o.optString("reason", ""),
            detail = o.optString("detail", ""),
            atMs = o.optLong("at_ms", 0L)
        )
    }
}

/** Empirical capability status row shown in Settings / Debug Elimination Chamber matrix. */
data class ChamberCapabilityStatus(
    val slot: CastSlot,
    val recipeId: String,
    val title: String,
    val status: String, // "VERIFIED" | "ELIMINATED" | "AVAILABLE"
    val detail: String
)

data class CastEliminationChamberState(
    val fingerprint: String,
    val verifiedRecipes: Set<String> = emptySet(),
    val quarantined: Map<String, QuarantineEntry> = emptyMap(), // key: "${slot.name}:${recipeId}"
    val failedAdapters: Set<String> = emptySet(),
    val transientEvents: List<TransientEvent> = emptyList(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun isQuarantined(slot: CastSlot, recipeId: String): Boolean =
        quarantined.containsKey("${slot.name}:$recipeId")

    fun isAdapterFailed(adapterKey: String): Boolean =
        failedAdapters.contains(adapterKey)

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", CURRENT_SCHEMA_VERSION)
        put("fingerprint", fingerprint)
        put("verified_recipes", JSONArray(verifiedRecipes.toList()))
        put("quarantined", JSONArray().apply { quarantined.values.forEach { put(it.toJson()) } })
        put("failed_adapters", JSONArray(failedAdapters.toList()))
        put("transient_events", JSONArray().apply { transientEvents.takeLast(24).forEach { put(it.toJson()) } })
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        // Bumped to v3 for the 8-slot orthogonal FeatureConstructorBank IDs (auto-clears legacy silo IDs).
        // M-7(a) adds the quarantined_at_ms field WITHOUT bumping the schema: old v3 files
        // simply lack the field and get their TTL clocks backfilled at first load.
        const val CURRENT_SCHEMA_VERSION = 3

        fun empty(fingerprint: String): CastEliminationChamberState =
            CastEliminationChamberState(fingerprint = fingerprint)

        fun fromJson(o: JSONObject, fallbackFp: String): CastEliminationChamberState {
            if (o.optInt("schema_version", 1) < CURRENT_SCHEMA_VERSION) {
                return empty(o.optString("fingerprint", fallbackFp).ifBlank { fallbackFp })
            }
            fun strSet(key: String): Set<String> {
                val arr = o.optJSONArray(key) ?: return emptySet()
                val out = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { out += it }
                }
                return out
            }
            val qMap = LinkedHashMap<String, QuarantineEntry>()
            val qArr = o.optJSONArray("quarantined")
            if (qArr != null) {
                for (i in 0 until qArr.length()) {
                    qArr.optJSONObject(i)?.let { QuarantineEntry.fromJson(it) }?.let { e ->
                        qMap["${e.slot.name}:${e.recipeId}"] = e
                    }
                }
            }
            val tList = ArrayList<TransientEvent>()
            val tArr = o.optJSONArray("transient_events")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    tArr.optJSONObject(i)?.let { tList += TransientEvent.fromJson(it) }
                }
            }
            return CastEliminationChamberState(
                fingerprint = o.optString("fingerprint", fallbackFp).ifBlank { fallbackFp },
                verifiedRecipes = strSet("verified_recipes"),
                quarantined = qMap,
                failedAdapters = strSet("failed_adapters"),
                transientEvents = tList,
                updatedAtMs = o.optLong("updated_at_ms", 0L)
            )
        }
    }
}

object CastEliminationChamber {
    private const val FILE_NAME = "elimination-chamber.json"

    /**
     * JVM-test seam for the chamber JSON codec (the SDK's android.jar stubs every org.json
     * method at plain-JVM runtime — same tolerance pattern as [AdapterJsonCodec] and
     * SessionTimeline's File-based init overload). The defaults below are the exact org.json
     * calls the chamber always made; Android behavior is untouched.
     */
    internal object ChamberJsonCodec {
        @Volatile var encode: (CastEliminationChamberState) -> String = { it.toJson().toString(2) }
        @Volatile var decode: (String, String) -> CastEliminationChamberState? = { text, fp ->
            runCatching { CastEliminationChamberState.fromJson(JSONObject(text), fp) }.getOrNull()
        }
    }

    /**
     * M-7(a): self_heal:*-sourced quarantines auto-lift 24 h after [QuarantineEntry.quarantinedAtMs].
     * One transient event (TV rebooting mid-OFFER) must not permanently demote a TV to its
     * slowest fallback; only an explicit user/feedback elimination is permanent.
     */
    const val SELF_HEAL_QUARANTINE_TTL_MS: Long = 24L * 60L * 60L * 1000L

    /** True for quarantines sourced from the self-healer (TTL-able), false for explicit/user eliminations. */
    fun isSelfHealQuarantine(entry: QuarantineEntry): Boolean = entry.reason.startsWith("self_heal:")

    /**
     * Pure TTL filter: drops `self_heal:*` quarantines whose 24 h window elapsed. Explicit
     * eliminations and unexpired self-heal quarantines survive. Returns [state] unchanged
     * when nothing lifted.
     */
    fun liftExpiredSelfHealQuarantines(
        state: CastEliminationChamberState,
        nowMs: Long
    ): CastEliminationChamberState {
        if (state.quarantined.isEmpty()) return state
        val remaining = state.quarantined.filterValues { entry ->
            !isSelfHealQuarantine(entry) ||
                entry.quarantinedAtMs <= 0L ||
                nowMs - entry.quarantinedAtMs < SELF_HEAL_QUARANTINE_TTL_MS
        }
        if (remaining.size == state.quarantined.size) return state
        return state.copy(quarantined = remaining, updatedAtMs = nowMs)
    }

    private fun fileFor(storeRoot: File, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(storeRoot, fingerprint), FILE_NAME)

    private fun fileFor(context: Context, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(context, fingerprint), FILE_NAME)

    /**
     * Lock-free parse + M-7(a) TTL maintenance. Returns the maintained state plus a dirty
     * flag (TTL clock backfilled or expired quarantine lifted) so callers holding the sidecar
     * file lock can persist the maintenance exactly once.
     */
    private fun parseLocked(storeRoot: File, fingerprint: String, nowMs: Long): Pair<CastEliminationChamberState, Boolean> {
        val f = fileFor(storeRoot, fingerprint)
        if (!f.isFile || f.length() < 8L) return CastEliminationChamberState.empty(fingerprint) to false
        var state = ChamberJsonCodec.decode(f.readText(Charsets.UTF_8), fingerprint)
            ?: CastEliminationChamberState.empty(fingerprint)
        var dirty = false
        // Backward compatibility: legacy JSON has no quarantined_at_ms — the 24 h TTL clock
        // starts at FIRST LOAD (backfill "now" so it persists and the window is honest).
        if (state.quarantined.any { it.value.quarantinedAtMs <= 0L }) {
            val backfilled = LinkedHashMap<String, QuarantineEntry>(state.quarantined.size)
            for ((k, e) in state.quarantined) {
                backfilled[k] = if (e.quarantinedAtMs > 0L) e else e.copy(quarantinedAtMs = nowMs)
            }
            state = state.copy(quarantined = backfilled)
            dirty = true
        }
        val lifted = liftExpiredSelfHealQuarantines(state, nowMs)
        if (lifted !== state) {
            state = lifted
            dirty = true
        }
        return state to dirty
    }

    /**
     * Loads the persisted chamber. M-7(a): expired self_heal:* quarantines lift here and the
     * cleaned state is persisted (under the sidecar file lock) so the recovery sticks;
     * legacy quarantines missing quarantined_at_ms get their TTL clock backfilled and saved.
     */
    fun load(storeRoot: File, fingerprint: String): CastEliminationChamberState {
        val f = fileFor(storeRoot, fingerprint)
        return CastAdapterStore.withStateFileLock(f) {
            val (state, dirty) = parseLocked(storeRoot, fingerprint, System.currentTimeMillis())
            if (dirty) {
                CastAdapterStore.atomicWriteText(f, ChamberJsonCodec.encode(state))
            }
            state
        }
    }

    fun load(context: Context, fingerprint: String): CastEliminationChamberState =
        load(CastAdapterStore.rootDir(context), fingerprint)

    /** Full-state persist under the sidecar file lock (intentional resets; merge-aware updates should use [applyAndSave]). */
    fun save(storeRoot: File, state: CastEliminationChamberState): Boolean {
        val f = fileFor(storeRoot, state.fingerprint)
        return CastAdapterStore.withStateFileLock(f) {
            CastAdapterStore.atomicWriteText(f, ChamberJsonCodec.encode(state))
        }
    }

    fun save(context: Context, state: CastEliminationChamberState): Boolean =
        save(CastAdapterStore.rootDir(context), state)

    /**
     * H-1(c) merge-aware persist: under the sidecar file lock, reloads the LATEST on-disk
     * chamber, applies the pure [mutator] onto it, and atomically writes the result — a
     * quarantine committed concurrently by the second coordinator instance (CastBridgeRuntime)
     * or another process can never be erased by a stale-derived full-file write. No-op
     * mutations never rewrite the file.
     */
    fun applyAndSave(
        storeRoot: File,
        fingerprint: String,
        mutator: (CastEliminationChamberState) -> CastEliminationChamberState
    ): CastEliminationChamberState {
        val f = fileFor(storeRoot, fingerprint)
        return CastAdapterStore.withStateFileLock(f) {
            val (latest, dirty) = parseLocked(storeRoot, fingerprint, System.currentTimeMillis())
            val next = mutator(latest)
            if (next != latest || dirty) {
                CastAdapterStore.atomicWriteText(f, ChamberJsonCodec.encode(next))
            }
            next
        }
    }

    fun applyAndSave(
        context: Context,
        fingerprint: String,
        mutator: (CastEliminationChamberState) -> CastEliminationChamberState
    ): CastEliminationChamberState = applyAndSave(CastAdapterStore.rootDir(context), fingerprint, mutator)

    fun clear(storeRoot: File, fingerprint: String): CastEliminationChamberState {
        val clean = CastEliminationChamberState.empty(fingerprint)
        save(storeRoot, clean)
        return clean
    }

    fun clear(context: Context, fingerprint: String): CastEliminationChamberState =
        clear(CastAdapterStore.rootDir(context), fingerprint)

    fun recordVerified(
        state: CastEliminationChamberState,
        adapter: CompiledCastAdapter
    ): CastEliminationChamberState {
        val nextVerified = state.verifiedRecipes + adapter.chosenRecipeIds.values
        val nextFailed = state.failedAdapters - adapter.adapterKey
        val nextQuarantined = state.quarantined.filterValues { entry ->
            adapter.chosenRecipeIds[entry.slot] != entry.recipeId
        }
        return state.copy(
            verifiedRecipes = nextVerified,
            quarantined = nextQuarantined,
            failedAdapters = nextFailed,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    fun recordTransient(
        state: CastEliminationChamberState,
        reason: String,
        detail: String
    ): CastEliminationChamberState {
        val next = (state.transientEvents + TransientEvent(reason, detail, System.currentTimeMillis())).takeLast(24)
        return state.copy(transientEvents = next, updatedAtMs = System.currentTimeMillis())
    }

    /**
     * Evidence-backed narrowest-slot attribution across orthogonal banks:
     *  - Always marks [adapter.adapterKey] failed so a broken tuple never repeats at rank #1.
     *  - Prefers causal slots supplied by [LogCausalAnalyzer] before falling back to [feedback.attributionSlots].
     *  - Searches all orthogonal bank alternatives compatible with the prior slot tokens.
     *  - M-7(b): an alternative only counts as viable when the FULL 8-slot branch still
     *    validates with it substituted in — the remaining slots' requires must be satisfied
     *    by the alternative's provides (both directions checked by [CastCubeCompiler.validateSelection]).
     *    The old prior-token-only check reported phantom alternatives that dead-ended the
     *    branch anyway, quarantining lanes with no real fallback.
     */
    fun recordFailure(
        state: CastEliminationChamberState,
        adapter: CompiledCastAdapter,
        vec: SinkVector,
        feedback: VisualFeedback,
        detail: String,
        causalSlots: List<CastSlot> = emptyList()
    ): Pair<CastEliminationChamberState, QuarantineEntry?> {
        var chosenEntry: QuarantineEntry? = null
        val order = (causalSlots + feedback.attributionSlots).distinct()
        for (slot in order) {
            val curRecipe = adapter.recipes[slot] ?: continue
            val curId = curRecipe.id
            val priorSlots = CastSlot.ordered.filter { it.index < slot.index }
            val activeCaps = LinkedHashSet<CastCapToken>()
            val priorRecipes = ArrayList<CastRecipe>()
            for (ps in priorSlots) {
                adapter.recipes[ps]?.let { pr ->
                    priorRecipes += pr
                    activeCaps += pr.provides
                }
            }
            val alts = CastRecipeRegistry.candidatesForSlot(slot, vec)
                .filter { it.id != curId && it.id != "TRUST_REFUSE_DRM_WALL" }
                .filter { !state.isQuarantined(slot, it.id) }
                .filter { it.requires(vec, activeCaps) }
                .filter { CastCubeCompiler.runSilentBuildKernel(it, vec) == null }
                .filter { cand ->
                    priorRecipes.all { prev -> cand.id !in prev.conflictsWith && prev.id !in cand.conflictsWith }
                }
                .filter { cand ->
                    val hypothetical = LinkedHashMap(adapter.recipes)
                    hypothetical[slot] = cand
                    CastCubeCompiler.validateSelection(vec, hypothetical).valid
                }
            if (alts.isNotEmpty()) {
                val now = System.currentTimeMillis()
                chosenEntry = QuarantineEntry(
                    slot = slot,
                    recipeId = curId,
                    reason = detail.ifBlank { feedback.wireName },
                    feedback = feedback.name,
                    recordedAtMs = now,
                    quarantinedAtMs = now
                )
                break
            }
        }
        val nextFailed = state.failedAdapters + adapter.adapterKey
        val nextQ = if (chosenEntry != null) {
            state.quarantined + ("${chosenEntry.slot.name}:${chosenEntry.recipeId}" to chosenEntry)
        } else {
            state.quarantined
        }
        return state.copy(
            quarantined = nextQ,
            failedAdapters = nextFailed,
            updatedAtMs = System.currentTimeMillis()
        ) to chosenEntry
    }

    fun quarantineSlotRecipe(
        state: CastEliminationChamberState,
        slot: CastSlot,
        recipeId: String,
        reason: String
    ): CastEliminationChamberState {
        val now = System.currentTimeMillis()
        val entry = QuarantineEntry(slot, recipeId, reason, "RUNTIME_ERROR", now, now)
        return state.copy(
            quarantined = state.quarantined + ("${slot.name}:$recipeId" to entry),
            updatedAtMs = now
        )
    }

    /**
     * Builds an honest empirical matrix of Control & Container constructors for Settings UI
     * (mirrors EntropicLinux's `EliminationChamberReport` so eliminated paths are explicitly visible).
     */
    fun buildChamberMatrix(vec: SinkVector, state: CastEliminationChamberState): List<ChamberCapabilityStatus> {
        val out = ArrayList<ChamberCapabilityStatus>()
        for (slot in listOf(CastSlot.TALK, CastSlot.PACK)) {
            for (r in CastRecipeRegistry.candidatesForSlot(slot, vec)) {
                val q = state.quarantined["${slot.name}:${r.id}"]
                val kernelErr = CastCubeCompiler.runSilentBuildKernel(r, vec)
                val (status, detail) = when {
                    q != null -> "ELIMINATED" to "Quarantined (${q.reason})"
                    kernelErr != null -> "ELIMINATED" to kernelErr
                    r.id in state.verifiedRecipes -> "VERIFIED" to "Sight Gate confirmed"
                    else -> "AVAILABLE" to r.shortLabelTag
                }
                out += ChamberCapabilityStatus(slot, r.id, r.title, status, detail)
            }
        }
        return out
    }
}
