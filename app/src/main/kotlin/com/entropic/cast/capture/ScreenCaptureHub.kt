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
 *  - Routes VirtualDisplay through [EglSurfacePacer] (zero-copy GPU OES blit) so hardware encoders
 *    receive rock-steady 30 fps frames even on a motionless screen (fixing Qualcomm `encBufs=0`
 *    stalls in DLNA MPEG-TS & HLS) while keeping AirPlay in immediate frame-wakeup mode (<1 ms copy).
 *  - Transparently falls back to direct `VirtualDisplay.setSurface()` if EGL14 fails on exotic GPUs.
 *  - Starts ScreenCaptureService in foreground BEFORE getMediaProjection() (API 34-36 safe).
 *  - Refcounts itself in the process-wide [CaptureOwnership] registry (H-5): MainActivity
 *    and CastBridgeRuntime each own a hub, and a dying session (a second consented
 *    projection auto-stops the first on Android 14+) must never stop the one foreground
 *    service a live sibling projection still requires.
 */
class ScreenCaptureHub(private val context: Context) {

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionId: Int = CaptureOwnership.newSessionId()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var eglPacer: EglSurfacePacer? = null
    private var idleTexture: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    private var currentSurface: Surface? = null
    private var currentUsedDirectFallback: Boolean = false
    private var currentRevokeListener: (() -> Unit)? = null
    private var ownershipRegistered: Boolean = false
    @Volatile private var globalRevokeListener: (() -> Unit)? = null
    private var activeWidth: Int = 1280
    private var activeHeight: Int = 720
    private var activeDpi: Int = 320
    @Volatile private var contentWidth: Int = context.resources.displayMetrics.widthPixels.coerceAtLeast(320)
    @Volatile private var contentHeight: Int = context.resources.displayMetrics.heightPixels.coerceAtLeast(320)

    fun isActive(): Boolean = synchronized(lock) {
        projection != null && virtualDisplay != null
    }

    /** Latest screen content dimensions (updated live on phone portrait/landscape rotation). */
    fun capturedContentSize(): Pair<Int, Int> = contentWidth to contentHeight

    fun setGlobalRevokeListener(listener: (() -> Unit)?) {
        globalRevokeListener = listener
    }

    /**
     * Acquires MediaProjection from a fresh consent [permission] and creates the reusable
     * VirtualDisplay wired into [EglSurfacePacer] (or parked on an idle 1x1 Surface on fallback).
     * Safe to call from a background thread.
     */
    fun startSession(permission: ScreenCapturePermission, connId: Int = 0): Boolean {
        release(connId)
        // H-5: register as a live capture owner BEFORE startAndAwait() and getMediaProjection().
        // ScreenCaptureService.startAndAwait requires the caller to already hold ownership so a
        // dying sibling session's stop() sees our registration and no-ops instead of tearing down
        // the foreground service before getMediaProjection() runs.
        CaptureOwnership.PROCESS.acquire(sessionId)
        synchronized(lock) { ownershipRegistered = true }
        if (!ScreenCaptureService.startAndAwait(context)) {
            SessionTimeline.err("CAPTURE_HUB", "Foreground service did not become ready", connId = connId)
            abandonOwnershipAndStopService()
            return false
        }
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            SessionTimeline.err("CAPTURE_HUB", "MediaProjectionManager unavailable", connId = connId)
            abandonOwnershipAndStopService()
            return false
        }
        // Locals created below are published to hub fields only at the very end; track them
        // here so the catch can release everything even though release() still sees null fields.
        var activePacer: EglSurfacePacer? = null
        var tex: SurfaceTexture? = null
        var parkSurf: Surface? = null
        var localMp: MediaProjection? = null
        var localCb: MediaProjection.Callback? = null
        return try {
            val dm = context.resources.displayMetrics
            if (dm.widthPixels >= 320 && dm.heightPixels >= 320) {
                contentWidth = dm.widthPixels
                contentHeight = dm.heightPixels
            }
            val mp = mgr.getMediaProjection(permission.resultCode, permission.data)
            if (mp == null) {
                SessionTimeline.err("CAPTURE_HUB", "getMediaProjection() returned null", connId = connId)
                abandonOwnershipAndStopService()
                return false
            }
            localMp = mp
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    val perStream: (() -> Unit)?
                    synchronized(lock) {
                        if (projectionCallback !== this) return
                        perStream = currentRevokeListener
                        currentRevokeListener = null
                        currentSurface = null
                    }
                    SessionTimeline.state("CAPTURE_REVOKED", "Shared MediaProjection stopped by system/user", connId)
                    releaseInternal(stopProjection = false, connId = connId)
                    runCatching { perStream?.invoke() }
                    runCatching { globalRevokeListener?.invoke() }
                }

                override fun onCapturedContentResize(newWidth: Int, newHeight: Int) {
                    if (newWidth >= 240 && newHeight >= 240) {
                        contentWidth = newWidth
                        contentHeight = newHeight
                    }
                    SessionTimeline.state("CAPTURE_RESIZE", "content=${newWidth}x${newHeight}", connId)
                }

                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    SessionTimeline.state("CAPTURE_VIS", "isVisible=$isVisible", connId)
                }
            }
            localCb = cb

            val pacerCandidate = EglSurfacePacer(1280, 720)
            val pacerStarted = pacerCandidate.start(connId)
            activePacer = if (pacerStarted && pacerCandidate.inputSurface != null) pacerCandidate else null
            if (activePacer == null) {
                pacerCandidate.release()
            }

            // Surface-loss notification: the pacer parks silently after repeated swap errors;
            // post off the pacer thread so the hub never stalls command processing on `lock`.
            val pacerForCallback = activePacer
            pacerForCallback?.onOutputSurfaceLost = {
                mainHandler.post {
                    val perStream: (() -> Unit)?
                    synchronized(lock) {
                        if (eglPacer !== pacerForCallback) return@post
                        // The pacer destroyed this EGL window surface itself; drop the stale
                        // attach bookkeeping so later detach/attach calls see a clean state,
                        // AND hand the loss to the stream that owned the surface (mirroring
                        // the onStop path above) so its runner stops instead of continuing
                        // to feed a dead encoder. The projection itself stays alive.
                        perStream = currentRevokeListener
                        currentRevokeListener = null
                        currentSurface = null
                    }
                    SessionTimeline.err(
                        "CAPTURE_HUB",
                        "EGL pacer lost the encoder surface after repeated swap errors",
                        connId = connId
                    )
                    runCatching { perStream?.invoke() }
                }
            }

            tex = if (activePacer == null) SurfaceTexture(0).apply { setDefaultBufferSize(16, 16) } else null
            parkSurf = tex?.let { Surface(it) }
            val initialVdSurface = activePacer?.inputSurface ?: parkSurf
            if (initialVdSurface == null) {
                runCatching { mp.stop() }
                abandonOwnershipAndStopService()
                return false
            }

            val dpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(160)
            mp.registerCallback(cb, mainHandler)
            val vd = mp.createVirtualDisplay(
                "EntropicCastHub",
                1280,
                720,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                initialVdSurface,
                null,
                mainHandler
            )
            if (vd == null) {
                SessionTimeline.err("CAPTURE_HUB", "createVirtualDisplay() returned null", connId = connId)
                runCatching { activePacer?.release() }
                runCatching { parkSurf?.release() }
                runCatching { tex?.release() }
                runCatching { mp.unregisterCallback(cb) }
                runCatching { mp.stop() }
                abandonOwnershipAndStopService()
                return false
            }
            synchronized(lock) {
                projection = mp
                virtualDisplay = vd
                projectionCallback = cb
                eglPacer = activePacer
                idleTexture = tex
                idleSurface = parkSurf
                currentSurface = null
                currentUsedDirectFallback = false
                activeWidth = 1280
                activeHeight = 720
                activeDpi = dpi
            }
            val modeDesc = if (activePacer != null) "EGL14 zero-copy GPU pacer" else "direct VirtualDisplay fallback"
            SessionTimeline.state("CAPTURE_HUB_START", "Shared VirtualDisplay ready (1280x720 dpi=$dpi mode=$modeDesc)", connId)
            true
        } catch (t: Throwable) {
            SessionTimeline.err("CAPTURE_HUB", "Failed starting shared capture hub", t, connId)
            // release() reads the hub fields, which are still null here (the locals were never
            // published) and would early-return — so tear the locals down explicitly.
            runCatching { activePacer?.release() }
            runCatching { parkSurf?.release() }
            runCatching { tex?.release() }
            val deadMp = localMp
            val deadCb = localCb
            if (deadMp != null && deadCb != null) {
                runCatching { deadMp.unregisterCallback(deadCb) }
            }
            runCatching { deadMp?.stop() }
            // H-5: this session never went live — drop our capture-ownership registration
            // so the refcounted service stop can run, and so we never pin the FGS ourselves.
            abandonOwnershipAndStopService()
            release(connId)
            false
        }
    }

    /**
     * Redirects the live VirtualDisplay into [targetSurface] at [width]x[height] and [fps].
     * When [steadyPacing] is true (DLNA TS/HLS), the GPU pacer emits steady [fps] frames even on
     * static screens; when false (AirPlay), frames blit immediately on update with 100 ms keepalive.
     */
    fun attachOutputSurface(
        targetSurface: Surface,
        width: Int,
        height: Int,
        fps: Int = 30,
        steadyPacing: Boolean = true,
        connId: Int = 0,
        preferDirectSurface: Boolean = false,
        onRevoked: (() -> Unit)? = null
    ): Boolean {
        val w = width.coerceAtLeast(320)
        val h = height.coerceAtLeast(240)
        val vd: VirtualDisplay
        val pacer: EglSurfacePacer?
        val dpi: Int
        synchronized(lock) {
            vd = virtualDisplay ?: return false
            if (projection == null) return false
            pacer = eglPacer
            dpi = activeDpi.coerceAtLeast(160)
            // Ensure VirtualDisplay feeds the pacer's OES surface if we previously fell back to direct
            if (!preferDirectSurface && pacer != null && currentUsedDirectFallback) {
                pacer.inputSurface?.takeIf { it.isValid }?.let { runCatching { vd.surface = it } }
                currentUsedDirectFallback = false
            }
        }

        if (preferDirectSurface && pacer != null) {
            // Park EGL pacer on pbuffer before routing VirtualDisplay directly to targetSurface (e.g. ImageReader)
            pacer.detachOutput(null)
        }

        if (!preferDirectSurface && pacer != null) {
            // Attach to pacer FIRST so SurfaceTexture.setDefaultBufferSize(w, h) takes effect before vd.resize()
            val attached = pacer.attachOutput(
                surface = targetSurface,
                width = w,
                height = h,
                fps = fps,
                steady = steadyPacing,
                connId = connId
            )
            if (attached) {
                var revokedWhileAttaching = false
                synchronized(lock) {
                    if (projection == null || virtualDisplay == null) {
                        // Projection was revoked concurrently while attaching
                        revokedWhileAttaching = true
                    } else {
                        if (w != activeWidth || h != activeHeight) {
                            runCatching { vd.resize(w, h, dpi) }
                            activeWidth = w
                            activeHeight = h
                        }
                        currentSurface = targetSurface
                        currentUsedDirectFallback = false
                        currentRevokeListener = onRevoked
                    }
                }
                if (revokedWhileAttaching) {
                    // Low-29: the pacer already created the EGL window surface for
                    // targetSurface; a plain false return would leave it attached and
                    // let the pacer discover the dead surface only via the 5-strike
                    // swap-error park (~5 failed eglSwapBuffers + a spurious CAPTURE_HUB
                    // error log). Detach immediately — same pacer generation, so any
                    // still-queued stale Attach is skipped too.
                    pacer.detachOutput(targetSurface)
                    SessionTimeline.state(
                        "CAPTURE_DETACH",
                        "Projection revoked during pacer attach; EGL output detached",
                        connId
                    )
                    return false
                }
                SessionTimeline.state(
                    "CAPTURE_ATTACH",
                    "GPU pacer -> encoder surface ${w}x${h}@${fps}fps steady=$steadyPacing",
                    connId
                )
                return true
            }
            SessionTimeline.state("CAPTURE_ATTACH", "GPU pacer attach failed; falling back to direct VirtualDisplay surface", connId)
            // Invalidate any Attach still queued in the pacer (e.g. this call timed out on a
            // stalled pacer thread) so it cannot later create a second producer into the
            // encoder surface we are about to wire directly to the VirtualDisplay.
            pacer.detachOutput(null)
        }

        // Direct VirtualDisplay attach (requested by ImageReader or fallback when EGL is unavailable)
        return synchronized(lock) {
            val liveVd = virtualDisplay ?: return@synchronized false
            if (projection == null) return@synchronized false
            runCatching {
                if (w != activeWidth || h != activeHeight) {
                    runCatching { liveVd.resize(w, h, dpi) }
                    activeWidth = w
                    activeHeight = h
                }
                liveVd.surface = targetSurface
                currentSurface = targetSurface
                currentUsedDirectFallback = true
                currentRevokeListener = onRevoked
                SessionTimeline.state(
                    "CAPTURE_ATTACH",
                    "VirtualDisplay direct -> ${if (preferDirectSurface) "direct-frame" else "encoder"} surface ${w}x${h}",
                    connId
                )
                true
            }.onFailure { t ->
                SessionTimeline.err("CAPTURE_ATTACH", "Failed swapping VirtualDisplay surface", t, connId)
            }.getOrDefault(false)
        }
    }

    /**
     * Detaches the encoder surface (synchronously destroying its EGLWindowSurface or parking
     * VirtualDisplay on the idle surface) so the encoder can be safely stopped/released without
     * tearing down MediaProjection.
     */
    fun detachOutputSurface(targetSurface: Surface?, connId: Int = 0) {
        val pacer: EglSurfacePacer?
        val usedDirect: Boolean
        val vd: VirtualDisplay?
        val park: Surface?
        synchronized(lock) {
            if (targetSurface != null && currentSurface !== targetSurface) return
            pacer = eglPacer
            usedDirect = currentUsedDirectFallback
            vd = virtualDisplay
            park = if (pacer != null) pacer.inputSurface else idleSurface
            currentSurface = null
            currentRevokeListener = null
            currentUsedDirectFallback = false
        }
        if (pacer != null && !usedDirect) {
            pacer.detachOutput(targetSurface)
            SessionTimeline.state("CAPTURE_DETACH", "GPU pacer detached encoder surface", connId)
        } else if (vd != null && park != null && park.isValid) {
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
        val pacer: EglSurfacePacer?
        val parkSurf: Surface?
        val tex: SurfaceTexture?
        val wasRegistered: Boolean
        synchronized(lock) {
            vd = virtualDisplay
            mp = projection
            cb = projectionCallback
            pacer = eglPacer
            parkSurf = idleSurface
            tex = idleTexture
            wasRegistered = ownershipRegistered
            ownershipRegistered = false
            virtualDisplay = null
            projection = null
            projectionCallback = null
            eglPacer = null
            idleSurface = null
            idleTexture = null
            currentSurface = null
            currentUsedDirectFallback = false
            currentRevokeListener = null
        }
        if (vd != null || mp != null || pacer != null) {
            // Release VirtualDisplay BEFORE tearing down EglSurfacePacer's input SurfaceTexture!
            runCatching { vd?.release() }
            if (mp != null && cb != null) {
                runCatching { mp.unregisterCallback(cb) }
            }
            if (stopProjection) {
                runCatching { mp?.stop() }
            }
            runCatching { pacer?.release() }
            runCatching { parkSurf?.release() }
            runCatching { tex?.release() }
        }
        if (wasRegistered) {
            // H-5: unregister from the process-wide owner set BEFORE touching the service.
            // ScreenCaptureService.stop() below then runs only when this was the last live
            // capture session — a dying session must not kill the FGS a sibling projection
            // (e.g. the one that just replaced us on Android 14+) still requires.
            //
            // R6 (L-15): the (release -> stop) pair is atomic under the ownership
            // transition lock — a new session's startAndAwait fast path must never
            // observe the foreground state in the gap between the two and proceed on a
            // service this release is about to stop.
            synchronized(CaptureOwnership.PROCESS.transitionLock) {
                CaptureOwnership.PROCESS.release(sessionId)
                ScreenCaptureService.stop(context)
            }
        }
        SessionTimeline.state("CAPTURE_HUB_STOP", "Shared MediaProjection released", connId)
    }

    /**
     * Drops this hub's capture-ownership registration (if still held) and asks the shared
     * foreground service to stop. Used by [startSession] failure paths that never went
     * live: the registration must not linger (it would pin the FGS forever), and the stop
     * itself is refcount-guarded inside ScreenCaptureService so a live sibling survives (H-5).
     */
    private fun abandonOwnershipAndStopService() {
        val wasRegistered = synchronized(lock) {
            val held = ownershipRegistered
            ownershipRegistered = false
            held
        }
        // R6 (L-15): same atomic (release -> stop) pairing as releaseInternal — under
        // the ownership transition lock so a concurrent startAndAwait fast path cannot
        // trust foreground state this failure path is about to invalidate.
        synchronized(CaptureOwnership.PROCESS.transitionLock) {
            if (wasRegistered) {
                CaptureOwnership.PROCESS.release(sessionId)
            }
            ScreenCaptureService.stop(context)
        }
    }
}
