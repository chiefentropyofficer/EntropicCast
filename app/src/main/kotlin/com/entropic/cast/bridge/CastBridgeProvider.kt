package com.entropic.cast.bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Exposes live EntropicCast state at `content://com.entropic.cast.provider/state` and
 * signature-gated headless control methods via [call] for EntropicUI's Cast dropdown.
 */
class CastBridgeProvider : ContentProvider() {

    private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
        addURI(CastBridgeContract.PROVIDER_AUTHORITY, "state", CODE_STATE)
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        if (uriMatcher.match(uri) != CODE_STATE) return null
        val ctx = context ?: return null
        val isSelf = Binder.getCallingUid() == Process.myUid()
        if (!isSelf && ctx.checkCallingPermission(CastBridgeContract.PERMISSION_CONTROL) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Caller requires ${CastBridgeContract.PERMISSION_CONTROL}")
        }
        val s = CastBridgeRuntime.currentState()
        val cursor = MatrixCursor(STATE_COLUMNS)
        cursor.addRow(
            arrayOf<Any>(
                s.phase,
                s.activeTarget,
                s.activePack,
                if (s.sealed) 1 else 0,
                s.bitrateKbps,
                s.fps,
                s.lastWriteMs,
                if (s.verifiedLive) 1 else 0,
                s.activeSsid,
                s.activeFingerprint,
                s.activeAdapterKey,
                s.activeHostIp,
                s.activeShortLabel,
                s.errorCode,
                s.errorTitle,
                s.errorExplanation,
                s.errorFixAction,
                s.errorFixLabel
            )
        )
        cursor.setNotificationUri(ctx.contentResolver, CastBridgeContract.STATE_URI)
        return cursor
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: return Bundle().apply { putBoolean(CastBridgeContract.KEY_OK, false) }
        val isSelf = Binder.getCallingUid() == Process.myUid()
        if (!isSelf && ctx.checkCallingPermission(CastBridgeContract.PERMISSION_CONTROL) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Caller requires ${CastBridgeContract.PERMISSION_CONTROL}")
        }
        return when (method) {
            CastBridgeContract.METHOD_GET_STATE -> CastBridgeRuntime.stateBundle(ctx)
            CastBridgeContract.METHOD_CHECK_WIFI -> CastBridgeRuntime.checkWifi(ctx)
            CastBridgeContract.METHOD_SCAN_DEVICES -> {
                val timeoutMs = extras?.getLong(CastBridgeContract.ARG_TIMEOUT_MS, 3500L) ?: 3500L
                CastBridgeRuntime.scanDevices(ctx, timeoutMs)
            }
            CastBridgeContract.METHOD_PROBE_AND_SOLVE -> {
                val host = extras?.getString(CastBridgeContract.ARG_HOST_IP).orEmpty()
                val airPlayPort = extras?.getInt(CastBridgeContract.ARG_AIRPLAY_PORT, 0) ?: 0
                CastBridgeRuntime.probeAndSolve(ctx, host, airPlayPort)
            }
            CastBridgeContract.METHOD_START_CAST -> {
                val label = extras?.getString(CastBridgeContract.ARG_SHORT_LABEL).orEmpty()
                CastBridgeRuntime.startCast(ctx, label)
            }
            CastBridgeContract.METHOD_STOP_CAST -> CastBridgeRuntime.stopCast(ctx, "Stopped via EntropicUI")
            CastBridgeContract.METHOD_SAVE_CAST -> CastBridgeRuntime.saveCastProfile(ctx, extras)
            else -> Bundle().apply {
                putBoolean(CastBridgeContract.KEY_OK, false)
                putString(CastBridgeContract.KEY_ERROR_CODE, "UNKNOWN_METHOD")
                putString(CastBridgeContract.KEY_ERROR_TITLE, "Unsupported Action")
                putString(CastBridgeContract.KEY_ERROR_EXPLANATION, "Unknown EntropicCast command.")
            }
        }
    }

    override fun getType(uri: Uri): String? =
        if (uriMatcher.match(uri) == CODE_STATE) {
            "vnd.android.cursor.item/vnd.${CastBridgeContract.PROVIDER_AUTHORITY}.state"
        } else null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val CODE_STATE = 1
        private val STATE_COLUMNS = arrayOf(
            "phase",
            "active_target",
            "active_pack",
            "sealed",
            "bitrate_kbps",
            "fps",
            "last_write_ms",
            "verified_live",
            "active_ssid",
            "active_fingerprint",
            "active_adapter_key",
            "active_host_ip",
            "active_short_label",
            "error_code",
            "error_title",
            "error_explanation",
            "error_fix_action",
            "error_fix_label"
        )
    }
}
