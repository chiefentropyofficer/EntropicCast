package com.entropic.cast.bridge

import android.net.Uri

/**
 * Shared IPC contract between EntropicUI (`com.entropic.ui`) and EntropicCast (`com.entropic.cast`).
 *
 * Mirrors EntropicLinux's coexistence pattern:
 * - Signature-gated permission [PERMISSION_CONTROL] protects all control calls and trampolines.
 * - Read-only `/state` cursor broadcasts live telemetry via `ContentResolver.notifyChange`.
 * - Zero raw shell text crosses the bridge; errors are structured plain-English payloads with
 *   a 1-tap [FIX_OPEN_WIFI] / [FIX_DISABLE_VPN] / [FIX_RETRY] / [FIX_OPEN_APP] action.
 */
object CastBridgeContract {
    const val PROVIDER_AUTHORITY = "com.entropic.cast.provider"
    const val PERMISSION_CONTROL = "com.entropic.cast.permission.CONTROL_CAST"
    const val ACTION_OPEN_PICKER = "com.entropic.cast.action.OPEN_PICKER"
    const val ACTION_STOP_CAST = "com.entropic.cast.action.STOP_CAST"

    val STATE_URI: Uri = Uri.parse("content://$PROVIDER_AUTHORITY/state")

    // Phases (kept identical to EntropicUI's EntropicCastBridge)
    const val PHASE_IDLE = "IDLE"
    const val PHASE_PROBING = "PROBING"
    const val PHASE_CASTING = "CASTING"
    const val PHASE_PAUSED = "PAUSED"
    const val PHASE_ERROR = "ERROR"

    // ContentProvider.call() methods
    const val METHOD_GET_STATE = "get_state"
    const val METHOD_CHECK_WIFI = "check_wifi"
    const val METHOD_SCAN_DEVICES = "scan_devices"
    const val METHOD_PROBE_AND_SOLVE = "probe_and_solve"
    const val METHOD_START_CAST = "start_cast"
    const val METHOD_STOP_CAST = "stop_cast"
    const val METHOD_SAVE_CAST = "save_cast"

    // Zero-shell error fix actions
    const val FIX_OPEN_WIFI = "OPEN_WIFI"
    const val FIX_DISABLE_VPN = "DISABLE_VPN"
    const val FIX_RETRY = "RETRY"
    const val FIX_OPEN_APP = "OPEN_APP"

    // Argument keys
    const val ARG_HOST_IP = "host_ip"
    const val ARG_AIRPLAY_PORT = "airplay_port"
    const val ARG_TIMEOUT_MS = "timeout_ms"
    const val ARG_SHORT_LABEL = "short_label"
    const val ARG_FINGERPRINT = "fingerprint"
    const val ARG_ADAPTER_KEY = "adapter_key"
    const val ARG_SSID = "ssid"
    const val ARG_SERVICES_JSON = "services_json"

    // Result keys
    const val KEY_OK = "ok"
    const val KEY_PHASE = "phase"
    const val KEY_ACTIVE_TARGET = "active_target"
    const val KEY_ACTIVE_PACK = "active_pack"
    const val KEY_SEALED = "sealed"
    const val KEY_VERIFIED_LIVE = "verified_live"
    // P-5: the phantom "live telemetry" keys (bitrate_kbps / fps / last_write_ms) were removed —
    // no code ever produced them (every bundle carried constant zeros). Readers fall back to
    // Bundle defaults, so nothing breaks; re-add deliberately alongside a real stats source.
    const val KEY_ACTIVE_SSID = "active_ssid"
    const val KEY_ACTIVE_FINGERPRINT = "active_fingerprint"
    const val KEY_ACTIVE_ADAPTER_KEY = "active_adapter_key"
    const val KEY_ACTIVE_HOST_IP = "active_host_ip"
    const val KEY_ACTIVE_SHORT_LABEL = "active_short_label"
    const val KEY_NEEDS_PERMISSION = "needs_permission"
    // P-2: the provider cannot startActivity() from ContentProvider.call() — Android 10+
    // silently blocks background-activity launches without throwing, so the consent dialog
    // never appeared and the dropdown hung in PROBING. start_cast instead returns a
    // PendingIntent for the FOREGROUND EntropicUI to launch from its own process.
    const val KEY_PERMISSION_PENDING_INTENT = "permission_pending_intent"
    const val KEY_CONNECTED = "connected"
    const val KEY_HAS_INTERNET = "has_internet"
    const val KEY_VPN_ACTIVE = "vpn_active"
    const val KEY_PHONE_IP = "phone_ip"
    const val KEY_GATEWAY_IP = "gateway_ip"
    const val KEY_DEVICES_JSON = "devices_json"
    const val KEY_SAVED_CASTS_JSON = "saved_casts_json"
    const val KEY_WINNER_JSON = "winner_json"
    const val KEY_ERROR_CODE = "error_code"
    const val KEY_ERROR_TITLE = "error_title"
    const val KEY_ERROR_EXPLANATION = "error_explanation"
    const val KEY_ERROR_FIX_ACTION = "error_fix_action"
    const val KEY_ERROR_FIX_LABEL = "error_fix_label"
}
