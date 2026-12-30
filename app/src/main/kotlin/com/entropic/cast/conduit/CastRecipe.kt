package com.entropic.cast.conduit

import com.entropic.cast.conduit.packs.AirPlayClassicPack
import com.entropic.cast.conduit.packs.AirPlayDynamicPack
import com.entropic.cast.conduit.packs.BrowserMsePack
import com.entropic.cast.conduit.packs.DlnaFloorPack
import com.entropic.cast.conduit.packs.GoogleCastV2Pack
import com.entropic.cast.conduit.packs.HisenseVidaaPack
import com.entropic.cast.conduit.packs.LgWebOsPack
import com.entropic.cast.conduit.packs.RokuEcpPack
import com.entropic.cast.conduit.packs.UniversalBrowserPack
import com.entropic.cast.conduit.packs.UniversalLinkPack
import com.entropic.cast.stream.AirPlayVideoProfile
import com.entropic.cast.stream.MuxProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * Atomic constructor recipe for one slot in the 7-slot casting DAG.
 */
data class CastRecipe(
    val id: String,
    val slot: CastSlot,
    val packId: String,
    val title: String,
    val description: String,
    val priority: Int,
    val requires: (SinkVector, Set<CastCapToken>) -> Boolean,
    val provides: Set<CastCapToken> = emptySet(),
    val conflictsWith: Set<String> = emptySet(),
    val params: Map<String, String> = emptyMap(),
    val weightPoints: Int = 10,
    val realizationRatio: Double = 1.0,
    val latencyClass: LatencyClass? = null,
    val videoProfile: AirPlayVideoProfile? = null,
    val muxProfile: MuxProfile? = null,
    val useQ3232Timestamps: Boolean? = null
)

interface ReceiverPack {
    val packId: String
    val label: String
    fun matches(vec: SinkVector): Boolean
    fun recipesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe>
}

object CastRecipeRegistry {
    private val packs: List<ReceiverPack> = listOf(
        UniversalLinkPack,
        AirPlayClassicPack,
        AirPlayDynamicPack,
        GoogleCastV2Pack,
        BrowserMsePack,
        LgWebOsPack,
        HisenseVidaaPack,
        RokuEcpPack,
        DlnaFloorPack,
        UniversalBrowserPack
    )

    fun activePacksFor(vec: SinkVector): List<ReceiverPack> =
        packs.filter { it.matches(vec) }

    fun candidatesForSlot(slot: CastSlot, vec: SinkVector): List<CastRecipe> {
        val seen = LinkedHashMap<String, CastRecipe>()
        for (p in activePacksFor(vec)) {
            for (r in p.recipesForSlot(slot, vec)) {
                seen.putIfAbsent(r.id, r)
            }
        }
        return seen.values.sortedByDescending { it.priority }
    }

    fun findById(id: String, vec: SinkVector): CastRecipe? =
        CastSlot.ordered.firstNotNullOfOrNull { s -> candidatesForSlot(s, vec).firstOrNull { it.id == id } }
}

data class SubsystemScoreEntry(
    val slot: CastSlot,
    val recipeId: String,
    val recipeTitle: String,
    val potentialPoints: Int,
    val actualPoints: Int,
    val status: String,
    val detail: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("slot", slot.name)
        put("recipe_id", recipeId)
        put("title", recipeTitle)
        put("potential", potentialPoints)
        put("actual", actualPoints)
        put("status", status)
        put("detail", detail)
    }

    companion object {
        fun fromJson(o: JSONObject): SubsystemScoreEntry = SubsystemScoreEntry(
            slot = CastSlot.fromName(o.optString("slot")) ?: CastSlot.LINK,
            recipeId = o.optString("recipe_id", ""),
            recipeTitle = o.optString("title", ""),
            potentialPoints = o.optInt("potential", 0),
            actualPoints = o.optInt("actual", 0),
            status = o.optString("status", "COMPILED"),
            detail = o.optString("detail", "")
        )
    }
}

data class CapabilityScorecard(
    val potentialTotal: Int,
    val actualTotal: Int,
    val percentage: Int,
    val sightGatePassed: Boolean,
    val latencyClass: LatencyClass,
    val entries: List<SubsystemScoreEntry>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("potential_total", potentialTotal)
        put("actual_total", actualTotal)
        put("percentage", percentage)
        put("sight_gate_passed", sightGatePassed)
        put("latency_class", latencyClass.name)
        put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): CapabilityScorecard {
            val arr = o.optJSONArray("entries")
            val list = ArrayList<SubsystemScoreEntry>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { list += SubsystemScoreEntry.fromJson(it) }
                }
            }
            val lcName = o.optString("latency_class", LatencyClass.VIEWING_FLOOR.name)
            val lc = LatencyClass.entries.firstOrNull { it.name == lcName } ?: LatencyClass.VIEWING_FLOOR
            return CapabilityScorecard(
                potentialTotal = o.optInt("potential_total", 100),
                actualTotal = o.optInt("actual_total", 0),
                percentage = o.optInt("percentage", 0),
                sightGatePassed = o.optBoolean("sight_gate_passed", false),
                latencyClass = lc,
                entries = list
            )
        }
    }
}

/**
 * In-memory solver candidate before persistence / Sight Gate sealing.
 */
data class CompiledCastAdapter(
    val adapterKey: String,
    val fingerprint: String,
    val recipes: Map<CastSlot, CastRecipe>,
    val compiledParams: Map<String, String>,
    val prioritySum: Int,
    val latencyClass: LatencyClass,
    val scorecard: CapabilityScorecard
) {
    val chosenRecipeIds: Map<CastSlot, String>
        get() = recipes.mapValues { it.value.id }

    fun laneKey(): String = compiledParams["lane"].orEmpty()

    fun diversityGroupKey(): String {
        val packId = recipes[CastSlot.PACK]?.id.orEmpty()
        val talkId = recipes[CastSlot.TALK]?.id.orEmpty()
        return when {
            laneKey() == "airplay" -> "airplay_classic"
            laneKey() == "airplay_dynamic" && packId == "PACK_AIRPLAY_DYN_AES_CTR" -> "airplay_dynamic_aes"
            laneKey() == "airplay_dynamic" -> "airplay_dynamic_clear"
            laneKey() == "cast_direct" -> "cast_direct"
            laneKey() == "cast_hls" -> "cast_hls"
            laneKey() == "cast_ts" -> "cast_ts"
            laneKey() == "tizen_direct" -> "tizen_direct"
            laneKey() == "tizen_mse" -> "tizen_browser_mse"
            laneKey() == "webos_direct" -> "webos_direct"
            laneKey() == "webos_mse" -> "webos_mse"
            laneKey() == "vidaa_direct" -> "vidaa_direct"
            laneKey() == "roku_ecp" -> "roku_ecp"
            laneKey() == "universal_direct" -> "universal_direct"
            packId == "PACK_RTSP_RTP_H264" -> "dlna_rtsp_mirror"
            packId == "PACK_MPEGTS_LIVE_ENDLESS" -> "dlna_ts_live"
            packId == "PACK_MPEGTS_SIZED_1H" -> "dlna_ts_sized"
            packId == "PACK_HLS_FAST_1S" -> "dlna_hls_fast"
            packId == "PACK_HLS_CUSHION_2S" -> "dlna_hls_cushion"
            else -> "$talkId:$packId"
        }
    }

    fun displayTitle(): String {
        val pack = recipes[CastSlot.PACK]
        return when (diversityGroupKey()) {
            "airplay_classic" -> {
                val vid = recipes[CastSlot.VIDEO]?.videoProfile?.label ?: recipes[CastSlot.VIDEO]?.title.orEmpty()
                val ts = compiledParams["tsMode"]?.takeIf { it != "bootUs" }?.let { " ($it)" }.orEmpty()
                "AirPlay Mirror · $vid$ts"
            }
            "airplay_dynamic_clear" -> "AirPlay Dynamic · Open Pairing (et=0)"
            "airplay_dynamic_aes" -> "AirPlay Dynamic · Open-Crypto (AES-CTR)"
            "cast_direct" -> "Google Cast · EntropicDirect HD (Zero-Lag)"
            "cast_hls" -> "Google Cast · Default Receiver HLS (CC1AD845)"
            "cast_ts" -> "Google Cast · Default Receiver Live TS"
            "tizen_direct" -> "EntropicDirect HD Mirror (Zero-Lag)"
            "tizen_browser_mse" -> "Tizen Browser Mirror (Low-Lat MSE)"
            "webos_direct" -> "LG webOS · EntropicDirect HD (Zero-Lag)"
            "webos_mse" -> "LG webOS · Browser MSE Mirror"
            "vidaa_direct" -> "Hisense VIDAA · EntropicDirect HD (Zero-Lag)"
            "roku_ecp" -> "Roku ECP · Live HLS Deeplink"
            "dlna_rtsp_mirror" -> "DLNA Realtime RTSP Mirror (~200ms)"
            "dlna_ts_live" -> "DLNA Live MPEG-TS (Endless)"
            "dlna_ts_sized" -> "DLNA Sized MPEG-TS (Legacy 1h)"
            "dlna_hls_fast" -> "DLNA Live HLS (Fast 1s)"
            "dlna_hls_cushion" -> "DLNA Live HLS (Cushioned 2s)"
            "universal_direct" -> "Universal Browser Mirror (QR / LAN URL)"
            else -> pack?.title ?: shortLabel()
        }
    }

    fun displaySubtitle(): String {
        val vid = recipes[CastSlot.VIDEO]?.title.orEmpty()
        val send = recipes[CastSlot.SEND]?.title.orEmpty()
        return "${latencyClass.label} · $vid · $send"
    }

    fun shortLabel(): String {
        val talk = recipes[CastSlot.TALK]?.id.orEmpty()
        val video = recipes[CastSlot.VIDEO]?.videoProfile?.label ?: recipes[CastSlot.VIDEO]?.title.orEmpty()
        val pack = recipes[CastSlot.PACK]?.title.orEmpty()
        val ts = compiledParams["tsMode"]?.let { " · $it" }.orEmpty()
        return "${latencyClass.label}: $video$ts · $pack (${scorecard.percentage}%) [$talk]"
    }

    fun toResolved(vec: SinkVector, source: String, sightGatePassed: Boolean): ResolvedCastAdapter =
        ResolvedCastAdapter(
            schemaVersion = ResolvedCastAdapter.CURRENT_SCHEMA_VERSION,
            adapterKey = adapterKey,
            fingerprint = fingerprint,
            sealedAtMs = System.currentTimeMillis(),
            source = source,
            sink = vec,
            chosenRecipeIds = chosenRecipeIds,
            compiledParams = compiledParams,
            latencyClass = latencyClass,
            scorecard = scorecard.copy(sightGatePassed = sightGatePassed)
        )
}

/**
 * Immutable sealed adapter persisted to files/conduit/sinks/<fp>/conduit-adapter.json.
 */
data class ResolvedCastAdapter(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val adapterKey: String,
    val fingerprint: String,
    val sealedAtMs: Long,
    val source: String, // "sight_gate" | "manual" | "rollback"
    val sink: SinkVector,
    val chosenRecipeIds: Map<CastSlot, String>,
    val compiledParams: Map<String, String>,
    val latencyClass: LatencyClass,
    val scorecard: CapabilityScorecard
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("adapter_key", adapterKey)
        put("fingerprint", fingerprint)
        put("sealed_at_ms", sealedAtMs)
        put("source", source)
        put("sink", sink.toJson())
        put("chosen_recipes", JSONObject().apply {
            chosenRecipeIds.forEach { (slot, id) -> put(slot.name, id) }
        })
        put("compiled_params", JSONObject().apply {
            compiledParams.forEach { (k, v) -> put(k, v) }
        })
        put("latency_class", latencyClass.name)
        put("scorecard", scorecard.toJson())
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromJson(o: JSONObject): ResolvedCastAdapter? = runCatching {
            val sinkObj = o.optJSONObject("sink") ?: return@runCatching null
            val scObj = o.optJSONObject("scorecard") ?: return@runCatching null
            val rObj = o.optJSONObject("chosen_recipes") ?: JSONObject()
            val recipes = LinkedHashMap<CastSlot, String>()
            rObj.keys().forEach { k ->
                val slot = CastSlot.fromName(k) ?: return@forEach
                val id = rObj.optString(k)
                if (id.isNotBlank()) recipes[slot] = id
            }
            val pObj = o.optJSONObject("compiled_params") ?: JSONObject()
            val params = LinkedHashMap<String, String>()
            pObj.keys().forEach { k -> params[k] = pObj.optString(k) }
            if (recipes.isEmpty()) return@runCatching null
            val adapterKey = o.optString("adapter_key", "")
            val fingerprint = o.optString("fingerprint", "")
            if (adapterKey.isBlank() || fingerprint.isBlank()) return@runCatching null
            val lcName = o.optString("latency_class", LatencyClass.VIEWING_FLOOR.name)
            val lc = LatencyClass.entries.firstOrNull { it.name == lcName } ?: LatencyClass.VIEWING_FLOOR
            ResolvedCastAdapter(
                schemaVersion = o.optInt("schema_version", 0),
                adapterKey = adapterKey,
                fingerprint = fingerprint,
                sealedAtMs = o.optLong("sealed_at_ms", 0L),
                source = o.optString("source", "sight_gate"),
                sink = SinkVector.fromJson(sinkObj),
                chosenRecipeIds = recipes,
                compiledParams = params,
                latencyClass = lc,
                scorecard = CapabilityScorecard.fromJson(scObj)
            )
        }.getOrNull()
    }
}
