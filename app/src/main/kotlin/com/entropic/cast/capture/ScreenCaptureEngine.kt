package com.entropic.cast.capture

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.entropic.cast.log.SessionTimeline
import java.util.concurrent.atomic.AtomicBoolean

/** One-shot MediaProjection consent token captured from the system prompt. */
data class ScreenCapturePermission(
    val resultCode: Int,
    val data: Intent
)

/**
 * Owns one MediaProjection token and one VirtualDisplay rendering straight into
 * a MediaCodec input Surface (zero GPU readback stage, Spec v6 §7.1).
 *
 * Contract enforced:
 *  1. ScreenCaptureService is in foreground BEFORE getMediaProjection().
 *  2. MediaProjection.Callback is registered BEFORE createVirtualDisplay().
 *  3. One VirtualDisplay per token; stop() is idempotent and safe from any thread.
 */
class ScreenCaptureEngine(private val context: Context) {

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val stopped = AtomicBoolean(false)

    fun start(
        permission: ScreenCapturePermission,
        width: Int,
        height: Int,
        densityDpi: Int,
        targetSurface: Surface,
        connId: Int = 0,
        onResize: ((Int, Int) -> Unit)? = null,
        onRevoked: () -> Unit
    ): Boolean {
        stopped.set(false)
        if (!ScreenCaptureService.startAndAwait(context)) {
            SessionTimeline.err("CAPTURE", "Foreground service did not become ready", connId = connId)
            return false
        }

        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            SessionTimeline.err("CAPTURE", "MediaProjectionManager unavailable", connId = connId)
            ScreenCaptureService.stop(context)
            return false
        }

        return try {
            val mp = mgr.getMediaProjection(permission.resultCode, permission.data)
            if (mp == null) {
                SessionTimeline.err("CAPTURE", "getMediaProjection() returned null", connId = connId)
                ScreenCaptureService.stop(context)
                return false
            }
            projection = mp

            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    SessionTimeline.state("CAPTURE_REVOKED", "MediaProjection stopped by system/user", connId)
                    onRevoked()
                }

                override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
                    SessionTimeline.state("CAPTURE_RESIZE", "content=${newWidth}x${newHeight}", connId)
                    onResize?.invoke(newWidth, newHeight)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    SessionTimeline.state("CAPTURE_VIS", "isVisible=$isVisible", connId)
                }
            }
            projectionCallback = cb
            mp.registerCallback(cb, Handler(Looper.getMainLooper()))

            val vd = mp.createVirtualDisplay(
                "EntropicCast",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                targetSurface,
                null,
                Handler(Looper.getMainLooper())
            )
            if (vd == null) {
                SessionTimeline.err("CAPTURE", "createVirtualDisplay() returned null", connId = connId)
                stop(connId)
                return false
            }
            virtualDisplay = vd
            SessionTimeline.state(
                "CAPTURE_START",
                "VirtualDisplay active ${width}x${height} dpi=$densityDpi flags=AUTO_MIRROR",
                connId
            )
            true
        } catch (t: Throwable) {
            SessionTimeline.err("CAPTURE", "Failed to start MediaProjection/VirtualDisplay", t, connId)
            stop(connId)
            false
        }
    }

    fun stop(connId: Int = 0) {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        val mp = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (mp != null && cb != null) {
            runCatching { mp.unregisterCallback(cb) }
        }
        runCatching { mp?.stop() }
        ScreenCaptureService.stop(context)
        SessionTimeline.state("CAPTURE_STOP", "MediaProjection and VirtualDisplay released", connId)
    }
}
