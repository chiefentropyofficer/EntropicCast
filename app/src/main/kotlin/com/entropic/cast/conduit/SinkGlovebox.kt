package com.entropic.cast.conduit

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Empirically learned per-receiver quirks persisted in private app storage (Phase D.1).
 * Keyed solely by hashed SinkFingerprint (no raw SSIDs/MACs/IPs in filenames).
 */
data class SinkGlovebox(
    val fingerprint: String,
    val rtspCooldownMs: Long = 5_000L,
    val rtspMaxAttempts: Int = 3,
    val mirrorLatencyMs: Int = 90,
    val postStreamReplyExpected: Boolean = false,
    val pollsTimingPort7010: Boolean = false,
    val avTransportControlUrl: String = "",
    val lastCooldownAtMs: Long = 0L,
    val cooldownCount: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fingerprint", fingerprint)
        put("rtsp_cooldown_ms", rtspCooldownMs)
        put("rtsp_max_attempts", rtspMaxAttempts)
        put("mirror_latency_ms", mirrorLatencyMs)
        put("post_stream_reply_expected", postStreamReplyExpected)
        put("polls_timing_7010", pollsTimingPort7010)
        put("av_transport_control_url", avTransportControlUrl)
        put("last_cooldown_at_ms", lastCooldownAtMs)
        put("cooldown_count", cooldownCount)
        put("updated_at_ms", updatedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject, fallbackFp: String): SinkGlovebox = SinkGlovebox(
            fingerprint = o.optString("fingerprint", fallbackFp).ifBlank { fallbackFp },
            rtspCooldownMs = o.optLong("rtsp_cooldown_ms", 5_000L).coerceIn(1_000L, 60_000L),
            rtspMaxAttempts = o.optInt("rtsp_max_attempts", 3).coerceIn(1, 5),
            mirrorLatencyMs = o.optInt("mirror_latency_ms", 90).coerceIn(30, 500),
            postStreamReplyExpected = o.optBoolean("post_stream_reply_expected", false),
            pollsTimingPort7010 = o.optBoolean("polls_timing_7010", false),
            avTransportControlUrl = o.optString("av_transport_control_url", ""),
            lastCooldownAtMs = o.optLong("last_cooldown_at_ms", 0L),
            cooldownCount = o.optInt("cooldown_count", 0),
            updatedAtMs = o.optLong("updated_at_ms", 0L)
        )
    }
}

object SinkGloveboxStore {
    private const val FILE_NAME = "glovebox.json"

    private fun fileFor(context: Context, fingerprint: String): File =
        File(CastAdapterStore.sinkDir(context, fingerprint), FILE_NAME)

    fun load(context: Context, fingerprint: String): SinkGlovebox {
        val f = fileFor(context, fingerprint)
        if (!f.isFile || f.length() < 8L) return SinkGlovebox(fingerprint)
        return runCatching {
            SinkGlovebox.fromJson(JSONObject(f.readText(Charsets.UTF_8)), fingerprint)
        }.getOrDefault(SinkGlovebox(fingerprint))
    }

    fun save(context: Context, box: SinkGlovebox): Boolean =
        CastAdapterStore.atomicWriteText(fileFor(context, box.fingerprint), box.toJson().toString(2))
}
