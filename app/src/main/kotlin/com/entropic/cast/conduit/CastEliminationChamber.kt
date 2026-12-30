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
    val recordedAtMs: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("slot", slot.name)
        put("recipe_id", recipeId)
        put("reason", reason)
        put("feedback", feedback)
        put("recorded_at_ms", recordedAtMs)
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
                recordedAtMs = o.optLong("recorded_at_ms", 0L)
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
        // Bumped to v3 for the 8-slot orthogonal FeatureConstructorBank IDs (auto-clears legacy silo IDs)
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

    private fun fileFor(context: Context, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(context, fingerprint), FILE_NAME)

    fun load(context: Context, fingerprint: String): CastEliminationChamberState {
        val f = fileFor(context, fingerprint)
        if (!f.isFile || f.length() < 8L) return CastEliminationChamberState.empty(fingerprint)
        return runCatching {
            CastEliminationChamberState.fromJson(JSONObject(f.readText(Charsets.UTF_8)), fingerprint)
        }.getOrDefault(CastEliminationChamberState.empty(fingerprint))
    }

    fun save(context: Context, state: CastEliminationChamberState): Boolean =
        CastAdapterStore.atomicWriteText(fileFor(context, state.fingerprint), state.toJson().toString(2))

    fun clear(context: Context, fingerprint: String): CastEliminationChamberState {
        val clean = CastEliminationChamberState.empty(fingerprint)
        save(context, clean)
        return clean
    }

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
            if (alts.isNotEmpty()) {
                chosenEntry = QuarantineEntry(
                    slot = slot,
                    recipeId = curId,
                    reason = detail.ifBlank { feedback.wireName },
                    feedback = feedback.name,
                    recordedAtMs = System.currentTimeMillis()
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
        val entry = QuarantineEntry(slot, recipeId, reason, "RUNTIME_ERROR", System.currentTimeMillis())
        return state.copy(
            quarantined = state.quarantined + ("${slot.name}:$recipeId" to entry),
            updatedAtMs = System.currentTimeMillis()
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
