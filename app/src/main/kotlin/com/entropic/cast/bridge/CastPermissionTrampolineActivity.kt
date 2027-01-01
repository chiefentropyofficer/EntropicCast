package com.entropic.cast.bridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import com.entropic.cast.capture.ScreenCapturePermission

/**
 * Minimal transparent trampoline Activity solely for Android's mandatory one-time
 * `MediaProjection` consent dialog when launching a cast from EntropicUI's dropdown.
 */
class CastPermissionTrampolineActivity : Activity() {

    /**
     * R4-4: the start-intent epoch token this trampoline was launched under. Echoed
     * back to CastBridgeRuntime so the grant resolves against the epoch that captured
     * it — not against whatever sits in the shared pendingStartToken slot when the
     * user finally answers the prompt.
     */
    private fun startTokenExtra(): Long = runCatching {
        intent.getLongExtra(CastBridgeRuntime.EXTRA_START_TOKEN, 0L)
    }.getOrDefault(0L)

    /**
     * R5-1: set on every path that already delivered a consent result, so the
     * [onDestroy] abandonment echo fires only when the activity is destroyed WITHOUT a
     * result (system kill, task removal, OEM finish-while-covered).
     */
    private var resolved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            resolved = true
            CastBridgeRuntime.onMediaProjectionResult(this, null, startTokenExtra())
            finish()
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
        }.onFailure {
            resolved = true
            CastBridgeRuntime.onMediaProjectionResult(this, null, startTokenExtra())
            finish()
        }
    }

    @Deprecated("Pure Android SDK without AndroidX Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            resolved = true
            val perm = if (resultCode == RESULT_OK && data != null) {
                ScreenCapturePermission(resultCode, data)
            } else {
                null
            }
            CastBridgeRuntime.onMediaProjectionResult(this, perm, startTokenExtra())
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!resolved) {
            // R5-1: destroyed without a consent result — the consent flow is dead. Echo
            // a null result so the runtime consumes the in-flight intent instead of
            // refusing every future startCast with START_ALREADY_PENDING forever (the
            // runtime's TTL is the belt for the case where even this echo is lost).
            resolved = true
            CastBridgeRuntime.onMediaProjectionResult(this, null, startTokenExtra())
        }
    }

    companion object {
        private const val REQ_CAPTURE = 9104
    }
}
