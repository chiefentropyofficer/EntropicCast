package com.entropic.cast.capture

import android.content.Intent

/**
 * One-shot MediaProjection consent token captured from the system prompt.
 *
 * API 29+ makes the consent Intent single-use: the first getMediaProjection() consumes
 * it and any later getMediaProjection(resultCode, data) with the same Intent throws.
 * Exactly one component may ever feed a given token to MediaProjectionManager — in
 * EntropicCast that is always ScreenCaptureHub.startSession(); every other consumer
 * (a projection revoked mid-handshake leaves the hub inactive) must fail honestly as
 * projection-revoked instead of re-using the dead token (M-21).
 */
data class ScreenCapturePermission(
    val resultCode: Int,
    val data: Intent
)
