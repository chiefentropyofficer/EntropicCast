package com.entropic.cast.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.entropic.cast.log.SessionTimeline

/**
 * Shared live screen-capture hub owning ONE MediaProjection + VirtualDisplay across
 * ConduitCube candidate switches and self-heal passes.
 *
 * Avoids re-prompting Android 14-16's one-shot MediaProjection dialog between Candidate #1 -> #2 -> #3:
 *  - Parks the VirtualDisplay onto a 1x1 dummy SurfaceTexture when idle between candidates.
 *  - Atomically resizes and swaps to each lane's MediaCodec input Surface via VirtualDisplay.setSurface().
 *  - Starts ScreenCaptureService in foreground BEFORE getMediaProjection() (API 34-36 safe).
 */
class ScreenCaptureHub(private val context: Context) {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var idleTexture: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    private var currentSurface: Surface? = null
    private var currentRevokeListener: (() -> Unit)? = null
    @Volatile private var globalRevokeListener: (() -> Unit)? = null
    private var activeWidth: Int = 1280
    private var activeHeight: Int = 720
    private var activeDpi: Int = 320

    fun isActive(): Boolean = synchronized(lock) {
        projection != null && virtualDisplay != null
    }

    fun setGlobalRevokeListener(listener: (() -> Unit)?) {
        globalRevokeListener = listener
    }

    /**
     * Acquires MediaProjection from a fresh consent [permission] and creates the reusable
     * VirtualDisplay parked on an idle 1x1 Surface. Safe to call from a background thread.
     */
    fun startSession(permission: ScreenCapturePermission, connId: Int = 0): Boolean {
        release(connId)
        if (!ScreenCaptureService.startAndAwait(context)) {
            SessionTimeline.err("CAPTURE_HUB", "Foreground service did not become ready", connId = connId)
            return false
        }
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            SessionTimeline.err("CAPTURE_HUB", "MediaProjectionManager unavailable", connId = connId)
            ScreenCaptureService.stop(context)
            return false
        }
        return try {
            val mp = mgr.getMediaProjection(permission.resultCode, permission.data)
            if (mp == null) {
                SessionTimeline.err("CAPTURE_HUB", "getMediaProjection() returned null", connId = connId)
                ScreenCaptureService.stop(context)
                return false
            }
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    SessionTimeline.state("CAPTURE_REVOKED", "Shared MediaProjection stopped by system/user", connId)
                    val perStream: (() -> Unit)?
                    synchronized(lock) {
                        perStream = currentRevokeListener
                        currentRevokeListener = null
                        currentSurface = null
                    }
                    releaseInternal(stopProjection = false, connId = connId)
                    runCatching { perStream?.invoke() }
                    runCatching { globalRevokeListener?.invoke() }
                }

                override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
                    SessionTimeline.state("CAPTURE_RESIZE", "content=${newWidth}x${newHeight}", connId)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    SessionTimeline.state("CAPTURE_VIS", "isVisible=$isVisible", connId)
                }
            }
            val tex = SurfaceTexture(0).apply { setDefaultBufferSize(16, 16) }
            val parkSurf = Surface(tex)
            val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            mp.registerCallback(cb, mainHandler)
            val vd = mp.createVirtualDisplay(
                "EntropicCastHub",
                1280,
                720,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                parkSurf,
                null,
                mainHandler
            )
            if (vd == null) {
                SessionTimeline.err("CAPTURE_HUB", "createVirtualDisplay() returned null", connId = connId)
                runCatching { parkSurf.release() }
                runCatching { tex.release() }
                runCatching { mp.unregisterCallback(cb) }
                runCatching { mp.stop() }
                ScreenCaptureService.stop(context)
                return false
            }
            synchronized(lock) {
                projection = mp
                virtualDisplay = vd
                projectionCallback = cb
                idleTexture = tex
                idleSurface = parkSurf
                currentSurface = null
                activeWidth = 1280
                activeHeight = 720
                activeDpi = dpi
            }
            SessionTimeline.state("CAPTURE_HUB_START", "Shared VirtualDisplay ready (1280x720 dpi=$dpi)", connId)
            true
        } catch (t: Throwable) {
            SessionTimeline.err("CAPTURE_HUB", "Failed starting shared capture hub", t, connId)
            release(connId)
            false
        }
    }

    /**
     * Atomically redirects the active VirtualDisplay into [targetSurface] at [width]x[height].
     * Returns false if the projection was revoked or not started.
     */
    fun attachOutputSurface(
        targetSurface: Surface,
        width: Int,
        height: Int,
        connId: Int = 0,
        onRevoked: (() -> Unit)? = null
    ): Boolean = synchronized(lock) {
        val vd = virtualDisplay ?: return@synchronized false
        if (projection == null) return@synchronized false
        val w = width.coerceAtLeast(320)
        val h = height.coerceAtLeast(240)
        val dpi = activeDpi.coerceAtLeast(160)
        runCatching {
            if (w != activeWidth || h != activeHeight) {
                vd.resize(w, h, dpi)
                activeWidth = w
                activeHeight = h
            }
            vd.surface = targetSurface
            currentSurface = targetSurface
            currentRevokeListener = onRevoked
            SessionTimeline.state("CAPTURE_ATTACH", "VirtualDisplay -> encoder surface ${w}x${h}", connId)
            true
        }.onFailure { t ->
            SessionTimeline.err("CAPTURE_ATTACH", "Failed swapping VirtualDisplay surface", t, connId)
        }.getOrDefault(false)
    }

    /**
     * Parks the VirtualDisplay back onto the idle 1x1 surface so the encoder can be safely
     * stopped/released without tearing down MediaProjection.
     */
    fun detachOutputSurface(targetSurface: Surface?, connId: Int = 0) = synchronized(lock) {
        val vd = virtualDisplay ?: return@synchronized
        if (targetSurface != null && currentSurface !== targetSurface) return@synchronized
        currentSurface = null
        currentRevokeListener = null
        val park = idleSurface
        if (park != null && park.isValid) {
            runCatching { vd.surface = park }
            SessionTimeline.state("CAPTURE_DETACH", "VirtualDisplay parked on idle surface", connId)
        }
    }

    fun release(connId: Int = 0) {
        releaseInternal(stopProjection = true, connId = connId)
    }

    private fun releaseInternal(stopProjection: Boolean, connId: Int) {
        val vd: VirtualDisplay?
        val mp: MediaProjection?
        val cb: MediaProjection.Callback?
        val parkSurf: Surface?
        val tex: SurfaceTexture?
        synchronized(lock) {
            vd = virtualDisplay
            mp = projection
            cb = projectionCallback
            parkSurf = idleSurface
            tex = idleTexture
            virtualDisplay = null
            projection = null
            projectionCallback = null
            idleSurface = null
            idleTexture = null
            currentSurface = null
            currentRevokeListener = null
        }
        if (vd == null && mp == null) return
        runCatching { vd?.release() }
        if (mp != null && cb != null) {
            runCatching { mp.unregisterCallback(cb) }
        }
        if (stopProjection) {
            runCatching { mp?.stop() }
        }
        runCatching { parkSurf?.release() }
        runCatching { tex?.release() }
        ScreenCaptureService.stop(context)
        SessionTimeline.state("CAPTURE_HUB_STOP", "Shared MediaProjection released", connId)
    }
}
