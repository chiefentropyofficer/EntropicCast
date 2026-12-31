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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            CastBridgeRuntime.onMediaProjectionResult(this, null)
            finish()
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CAPTURE)
        }.onFailure {
            CastBridgeRuntime.onMediaProjectionResult(this, null)
            finish()
        }
    }

    @Deprecated("Pure Android SDK without AndroidX Activity Result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            val perm = if (resultCode == RESULT_OK && data != null) {
                ScreenCapturePermission(resultCode, data)
            } else {
                null
            }
            CastBridgeRuntime.onMediaProjectionResult(this, perm)
        }
        finish()
    }

    companion object {
        private const val REQ_CAPTURE = 9104
    }
}
