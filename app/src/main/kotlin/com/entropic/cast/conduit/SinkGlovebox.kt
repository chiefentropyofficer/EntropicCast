package com.entropic.cast.conduit

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Empirically learned per-receiver quirks and self-heal parameter overrides persisted in private app storage.
 * Keyed solely by hashed SinkFingerprint (never alters another receiver's working baseline).
 *
 * When adding a new mutable field here, also add its line to [ConduitRevisionGate.gloveboxDelta]
 * so concurrent conduit merges do not silently drop it.
 */
data class SinkGlovebox(
    val fingerprint: String,
    val rtspCooldownMs: Long = 5_000L,
    val rtspMaxAttempts: Int = 3,
    val mirrorLatencyMs: Int = 90,
    val postStreamReplyExpected: Boolean = false,
    val pollsTimingPort7010: Boolean = false,
    val avTransportControlUrl: String = "",
    val connectionManagerControlUrl: String = "",
    val avTransportEventSubUrl: String = "",
    val dlnaStopBeforeSetUri: Boolean = false,
    val dlnaStopFirstMode: String = "AUTO", // AUTO | FORCE_ON | FORCE_OFF
    val dlnaOmitOrgPn: Boolean = false,
    val dlnaEmptyDidl: Boolean = false,
    val dlnaMimeOverride: String = "",
    val dlnaRangePolicy: String = "416_NONZERO",
    val dlnaUseGena: Boolean = false,
    val dlnaHttpPortOverride: Int = 0,
    val hlsSegmentSecOverride: Int = 0,
    val hlsStartSegmentsOverride: Int = 0,
    val videoForceBaseline: Boolean = false,
    val videoBitrateCapBps: Int = 0,
    val tizenAuthToken: String = "",
    val webOsClientKey: String = "",
    val castCustomAppId: String = "",
    val healPassCount: Int = 0,
    val lastHealSummary: String = "",
    val lastCooldownAtMs: Long = 0L,
    val cooldownCount: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun summaryText(): String = buildString {
        append("rtspRetry=$rtspMaxAttempts cooldown=${rtspCooldownMs}ms lat=${mirrorLatencyMs}ms")
        when {
            dlnaStopFirstMode == "FORCE_OFF" -> append(" skipStopFirst")
            dlnaStopFirstMode == "FORCE_ON" || dlnaStopBeforeSetUri -> append(" stopFirst")
        }
        if (dlnaOmitOrgPn) append(" omitPN")
        if (dlnaEmptyDidl) append(" emptyDIDL")
        if (dlnaMimeOverride.isNotBlank()) append(" mime=$dlnaMimeOverride")
        if (dlnaRangePolicy != "416_NONZERO") append(" range=$dlnaRangePolicy")
        if (dlnaHttpPortOverride > 0) append(" httpPort=$dlnaHttpPortOverride")
        if (hlsSegmentSecOverride > 0) append(" hlsSeg=${hlsSegmentSecOverride}s")
        if (hlsStartSegmentsOverride > 0) append(" hlsStart=$hlsStartSegmentsOverride")
        if (videoForceBaseline) append(" forceBaseline")
        if (videoBitrateCapBps > 0) append(" capBps=${videoBitrateCapBps / 1000}k")
        if (tizenAuthToken.isNotBlank()) append(" tizenPaired")
        if (webOsClientKey.isNotBlank()) append(" webOsPaired")
        if (castCustomAppId.isNotBlank()) append(" castApp=$castCustomAppId")
        if (healPassCount > 0) append(" heals=$healPassCount")
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", CURRENT_SCHEMA_VERSION)
        put("fingerprint", fingerprint)
        put("rtsp_cooldown_ms", rtspCooldownMs)
        put("rtsp_max_attempts", rtspMaxAttempts)
        put("mirror_latency_ms", mirrorLatencyMs)
        put("post_stream_reply_expected", postStreamReplyExpected)
        put("polls_timing_7010", pollsTimingPort7010)
        put("av_transport_control_url", avTransportControlUrl)
        put("conn_mgr_control_url", connectionManagerControlUrl)
        put("av_transport_event_url", avTransportEventSubUrl)
        put("dlna_stop_before_set_uri", dlnaStopBeforeSetUri)
        put("dlna_stop_first_mode", dlnaStopFirstMode)
        put("dlna_omit_org_pn", dlnaOmitOrgPn)
        put("dlna_empty_didl", dlnaEmptyDidl)
        put("dlna_mime_override", dlnaMimeOverride)
        put("dlna_range_policy", dlnaRangePolicy)
        put("dlna_use_gena", dlnaUseGena)
        put("dlna_http_port_override", dlnaHttpPortOverride)
        put("hls_seg_sec_override", hlsSegmentSecOverride)
        put("hls_start_segs_override", hlsStartSegmentsOverride)
        put("video_force_baseline", videoForceBaseline)
        put("video_bitrate_cap_bps", videoBitrateCapBps)
        put("tizen_auth_token", tizenAuthToken)
        put("webos_client_key", webOsClientKey)
        put("cast_custom_app_id", castCustomAppId)
        put("heal_pass_count", healPassCount)
        put("last_heal_summary", lastHealSummary)
        put("last_cooldown_at_ms", lastCooldownAtMs)
        put("cooldown_count", cooldownCount)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 3

        fun fromJson(o: JSONObject, fallbackFp: String): SinkGlovebox {
            val fp = o.optString("fingerprint", fallbackFp).ifBlank { fallbackFp }
            if (o.optInt("schema_version", 1) < CURRENT_SCHEMA_VERSION) {
                // Reset stale pre-v3 self-heal bitrate/baseline overrides while preserving discovered URLs & pairing keys
                return SinkGlovebox(
                    fingerprint = fp,
                    avTransportControlUrl = o.optString("av_transport_control_url", ""),
                    connectionManagerControlUrl = o.optString("conn_mgr_control_url", ""),
                    avTransportEventSubUrl = o.optString("av_transport_event_url", ""),
                    tizenAuthToken = o.optString("tizen_auth_token", ""),
                    webOsClientKey = o.optString("webos_client_key", ""),
                    castCustomAppId = o.optString("cast_custom_app_id", ""),
                    updatedAtMs = System.currentTimeMillis()
                )
            }
            val legacyStopFirst = o.optBoolean("dlna_stop_before_set_uri", false)
            val rawStopMode = o.optString("dlna_stop_first_mode", "").uppercase(java.util.Locale.ROOT)
            val stopMode = when (rawStopMode) {
                "FORCE_ON", "FORCE_OFF", "AUTO" -> rawStopMode
                else -> if (legacyStopFirst) "FORCE_ON" else "AUTO"
            }
            return SinkGlovebox(
                fingerprint = fp,
                rtspCooldownMs = o.optLong("rtsp_cooldown_ms", 5_000L).coerceIn(1_000L, 60_000L),
                rtspMaxAttempts = o.optInt("rtsp_max_attempts", 3).coerceIn(1, 5),
                mirrorLatencyMs = o.optInt("mirror_latency_ms", 90).coerceIn(30, 500),
                postStreamReplyExpected = o.optBoolean("post_stream_reply_expected", false),
                pollsTimingPort7010 = o.optBoolean("polls_timing_7010", false),
                avTransportControlUrl = o.optString("av_transport_control_url", ""),
                connectionManagerControlUrl = o.optString("conn_mgr_control_url", ""),
                avTransportEventSubUrl = o.optString("av_transport_event_url", ""),
                dlnaStopBeforeSetUri = legacyStopFirst,
                dlnaStopFirstMode = stopMode,
                dlnaOmitOrgPn = o.optBoolean("dlna_omit_org_pn", false),
                dlnaEmptyDidl = o.optBoolean("dlna_empty_didl", false),
                dlnaMimeOverride = o.optString("dlna_mime_override", ""),
                dlnaRangePolicy = o.optString("dlna_range_policy", "416_NONZERO"),
                dlnaUseGena = o.optBoolean("dlna_use_gena", false),
                dlnaHttpPortOverride = o.optInt("dlna_http_port_override", 0),
                hlsSegmentSecOverride = o.optInt("hls_seg_sec_override", 0),
                hlsStartSegmentsOverride = o.optInt("hls_start_segs_override", 0),
                videoForceBaseline = o.optBoolean("video_force_baseline", false),
                videoBitrateCapBps = o.optInt("video_bitrate_cap_bps", 0),
                tizenAuthToken = o.optString("tizen_auth_token", ""),
                webOsClientKey = o.optString("webos_client_key", ""),
                castCustomAppId = o.optString("cast_custom_app_id", ""),
                healPassCount = o.optInt("heal_pass_count", 0),
                lastHealSummary = o.optString("last_heal_summary", ""),
                lastCooldownAtMs = o.optLong("last_cooldown_at_ms", 0L),
                cooldownCount = o.optInt("cooldown_count", 0),
                updatedAtMs = o.optLong("updated_at_ms", 0L)
            )
        }
    }
}

object SinkGloveboxStore {
    private const val FILE_NAME = "glovebox.json"

    /**
     * JVM-test seam for the glovebox JSON codec (the SDK's android.jar stubs every org.json
     * method at plain-JVM runtime — same tolerance pattern as [CastAdapterStore.AdapterJsonCodec]
     * and SessionTimeline's File-based init overload). The defaults below are the exact
     * org.json calls the store always made; Android behavior is untouched.
     */
    internal object GloveboxJsonCodec {
        @Volatile var encode: (SinkGlovebox) -> String = { it.toJson().toString(2) }
        @Volatile var decode: (String, String) -> SinkGlovebox = { text, fp ->
            runCatching { SinkGlovebox.fromJson(JSONObject(text), fp) }.getOrDefault(SinkGlovebox(fp))
        }
    }

    private fun fileFor(storeRoot: File, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(storeRoot, fingerprint), FILE_NAME)

    private fun fileFor(context: Context, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(context, fingerprint), FILE_NAME)

    /** Lock-free parse (writes are atomic tmp+rename, so a plain read can never be torn). */
    private fun parseFile(f: File, fingerprint: String): SinkGlovebox {
        if (!f.isFile || f.length() < 8L) return SinkGlovebox(fingerprint)
        return GloveboxJsonCodec.decode(f.readText(Charsets.UTF_8), fingerprint)
    }

    fun load(storeRoot: File, fingerprint: String): SinkGlovebox =
        parseFile(fileFor(storeRoot, fingerprint), fingerprint)

    fun load(context: Context, fingerprint: String): SinkGlovebox =
        load(CastAdapterStore.rootDir(context), fingerprint)

    /** Full-state persist under the sidecar file lock (intentional resets; merges should use [applyAndSave]). */
    fun save(storeRoot: File, box: SinkGlovebox): Boolean {
        val f = fileFor(storeRoot, box.fingerprint)
        return CastAdapterStore.withStateFileLock(f) {
            CastAdapterStore.atomicWriteText(f, GloveboxJsonCodec.encode(box))
        }
    }

    fun save(context: Context, box: SinkGlovebox): Boolean =
        save(CastAdapterStore.rootDir(context), box)

    /**
     * H-1(c) merge-aware persist: under the sidecar file lock, reloads the LATEST on-disk
     * glovebox, applies the pure field-scoped [mutator] onto it, and atomically writes the
     * result — a field committed concurrently by the second coordinator instance
     * (CastBridgeRuntime) or another process can never be erased by a stale-derived
     * full-file write. No-op mutations never rewrite the file.
     */
    fun applyAndSave(
        storeRoot: File,
        fingerprint: String,
        mutator: (SinkGlovebox) -> SinkGlovebox
    ): SinkGlovebox {
        val f = fileFor(storeRoot, fingerprint)
        return CastAdapterStore.withStateFileLock(f) {
            val latest = parseFile(f, fingerprint)
            val next = mutator(latest)
            if (next != latest) {
                CastAdapterStore.atomicWriteText(f, GloveboxJsonCodec.encode(next))
            }
            next
        }
    }

    fun applyAndSave(
        context: Context,
        fingerprint: String,
        mutator: (SinkGlovebox) -> SinkGlovebox
    ): SinkGlovebox = applyAndSave(CastAdapterStore.rootDir(context), fingerprint, mutator)

    fun clear(storeRoot: File, fingerprint: String): SinkGlovebox {
        val clean = SinkGlovebox(fingerprint)
        save(storeRoot, clean)
        return clean
    }

    fun clear(context: Context, fingerprint: String): SinkGlovebox =
        clear(CastAdapterStore.rootDir(context), fingerprint)
}
