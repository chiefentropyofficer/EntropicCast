package com.entropic.cast.capture

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.entropic.cast.log.SessionTimeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Zero-copy GPU OpenGL ES 2.0 / EGL14 frame pacer between MediaProjection's VirtualDisplay
 * and MediaCodec's input Surface.
 *
 * Solves the Qualcomm/Exynos hardware encoder stall (`encBufs=0` for 6+ seconds on static
 * screens when `KEY_REPEAT_PREVIOUS_FRAME_AFTER` is ignored by the driver):
 *  - VirtualDisplay renders permanently into this pacer's external OES [inputSurface].
 *  - In `steadyPacing = true` mode (DLNA MPEG-TS & HLS), ticks deterministically at [targetFps]
 *    (e.g. 30 fps / 33.3 ms), re-blitting the latest GPU texture with monotonic presentation
 *    timestamps so MediaCodec never starves and A/V stays locked even on a motionless screen.
 *  - In `steadyPacing = false` mode (AirPlay low-latency mirror), blits immediately on every
 *    VirtualDisplay frame wakeup (<1 ms GPU copy) with a 100 ms idle repeat keepalive.
 *
 * Pure Android SDK (EGL14 + GLES20 + EGLExt); zero third-party or NDK dependencies.
 */
internal class EglSurfacePacer(
    initialWidth: Int = 1280,
    initialHeight: Int = 720
) {
    private val signalLock = ReentrantLock()
    private val signalCond = signalLock.newCondition()
    private val running = AtomicBoolean(false)

    @Volatile var inputSurface: Surface? = null
        private set
    @Volatile private var inputTexture: SurfaceTexture? = null
    @Volatile private var pacerThread: Thread? = null

    /**
     * Invoked at most once when the pacer parks after repeated eglSwapBuffers failures destroy
     * the output surface, so the hub can drop stale attach bookkeeping instead of freezing
     * the cast silently while the pacer sits parked.
     */
    @Volatile var onOutputSurfaceLost: (() -> Unit)? = null

    /**
     * Generation tag for queued attach/detach commands, bumped whenever the current output is
     * detached or the pacer released, so a stale queued Attach is skipped instead of executing.
     */
    @Volatile private var generation: Int = 0

    private var framePending = false
    private var hasReceivedFrame = false

    private var currentOutSurface: Surface? = null
    private var outWidth: Int = initialWidth.coerceAtLeast(320)
    private var outHeight: Int = initialHeight.coerceAtLeast(240)
    private var targetFps: Int = 30
    private var steadyPacing: Boolean = true
    private var activeConnId: Int = 0
    private var lastPtsNs: Long = 0L

    private sealed class PacerCmd(val done: CountDownLatch = CountDownLatch(1)) {
        var success: Boolean = false

        /** Tagged with the pacer's generation at enqueue time; mismatch means the command is stale. */
        var generation: Int = 0

        class Attach(
            val surface: Surface,
            val width: Int,
            val height: Int,
            val fps: Int,
            val steady: Boolean,
            val connId: Int
        ) : PacerCmd()

        class Detach(val surface: Surface?) : PacerCmd()
    }

    private val pendingCmds = ArrayDeque<PacerCmd>()

    /**
     * Starts the dedicated EGL14 render thread and creates the OES [inputSurface].
     * Blocks until EGL + GLES20 shaders are initialized (or fails safely, returning false).
     */
    fun start(connId: Int = 0): Boolean {
        if (running.get()) return inputSurface != null
        val ready = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        running.set(true)
        val t = Thread({
            renderLoop(ready, ok, connId)
        }, "egl-surface-pacer").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
        pacerThread = t
        t.start()
        val completed = runCatching { ready.await(2000L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!completed || !ok.get() || inputSurface == null) {
            release()
            return false
        }
        return true
    }

    /**
     * Attaches a MediaCodec input [surface] synchronously on the EGL thread.
     * Safe to call repeatedly across Conduit candidate switches without recreating VirtualDisplay.
     */
    fun attachOutput(
        surface: Surface,
        width: Int,
        height: Int,
        fps: Int = 30,
        steady: Boolean = true,
        connId: Int = 0
    ): Boolean {
        if (!running.get() || !surface.isValid) return false
        val cmd = PacerCmd.Attach(
            surface = surface,
            width = width.coerceAtLeast(320),
            height = height.coerceAtLeast(240),
            fps = fps.coerceIn(15, 60),
            steady = steady,
            connId = connId
        )
        val queued = signalLock.withLock {
            if (!running.get()) {
                false
            } else {
                cmd.generation = generation
                pendingCmds.addLast(cmd)
                signalCond.signalAll()
                true
            }
        }
        if (!queued) return false
        val waited = runCatching { cmd.done.await(1500L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        return waited && cmd.success
    }

    /**
     * Synchronously destroys the EGLWindowSurface bound to [surface] (or whichever output is active)
     * so the caller can safely stop/release MediaCodec immediately afterward.
     */
    fun detachOutput(surface: Surface? = null) {
        if (!running.get()) return
        val cmd = PacerCmd.Detach(surface)
        val queued = signalLock.withLock {
            if (!running.get()) {
                false
            } else {
                cmd.generation = generation
                // Bump so an Attach still queued behind this detach (e.g. a previous
                // attachOutput that already timed out on a stalled pacer thread) is skipped
                // as stale instead of later creating a second producer into the encoder surface.
                generation++
                pendingCmds.addLast(cmd)
                signalCond.signalAll()
                true
            }
        }
        if (!queued) return
        runCatching { cmd.done.await(1500L, TimeUnit.MILLISECONDS) }
    }

    fun release() {
        running.set(false)
        signalLock.withLock {
            generation++
            while (pendingCmds.isNotEmpty()) {
                val c = pendingCmds.removeFirst()
                c.success = false
                c.done.countDown()
            }
            signalCond.signalAll()
        }
        val t = pacerThread
        pacerThread = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1500L) }
        }
        inputSurface = null
        inputTexture = null
    }

    private fun renderLoop(ready: CountDownLatch, startOk: AtomicBoolean, initConnId: Int) {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglConfig: EGLConfig? = null
        var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var outputEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var program = 0
        var oesTexId = 0
        var st: SurfaceTexture? = null
        var inSurf: Surface? = null
        var frameCbThread: HandlerThread? = null

        var eglInitialized = false
        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw IllegalStateException("eglGetDisplay failed")
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                throw IllegalStateException("eglInitialize failed err=0x${Integer.toHexString(EGL14.eglGetError())}")
            }
            eglInitialized = true

            eglConfig = chooseEglConfig(eglDisplay, recordable = true)
                ?: chooseEglConfig(eglDisplay, recordable = false)
                ?: throw IllegalStateException("No matching EGL14 ES2 config")

            val ctxAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw IllegalStateException("eglCreateContext failed err=0x${Integer.toHexString(EGL14.eglGetError())}")
            }

            val pbAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbAttribs, 0)
            if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
                throw IllegalStateException("eglCreatePbufferSurface failed")
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent(pbuffer) failed")
            }

            program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
            if (program == 0) {
                throw IllegalStateException("GLES20 shader program link failed")
            }
            val aPosLoc = GLES20.glGetAttribLocation(program, "aPosition")
            val aTexLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
            val uTexMatLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
            val uSamplerLoc = GLES20.glGetUniformLocation(program, "sTexture")

            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            oesTexId = texIds[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            // Dedicated callback thread: the pacer thread has no Looper, so the single-arg
            // setOnFrameAvailableListener would post every frame callback onto the MAIN
            // looper, contending UI work for signalLock on each of the 30-60 frames per second.
            val cbThread = HandlerThread("egl-frame-callback").apply {
                isDaemon = true
                start()
            }
            frameCbThread = cbThread
            val frameCbHandler = Handler(cbThread.looper)
            st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(outWidth, outHeight)
                setOnFrameAvailableListener(
                    {
                        signalLock.withLock {
                            framePending = true
                            signalCond.signalAll()
                        }
                    },
                    frameCbHandler
                )
            }
            inSurf = Surface(st)
            inputTexture = st
            inputSurface = inSurf

            val quadPos = allocateFloatBuffer(FULL_QUAD_COORDS)
            val quadTex = allocateFloatBuffer(FULL_TEX_COORDS)
            val stMatrix = FloatArray(16)
            Matrix.setIdentityM(stMatrix, 0)

            startOk.set(true)
            ready.countDown()
            SessionTimeline.state("EGL_PACER", "Started zero-copy GPU pacer (${outWidth}x$outHeight)", initConnId)

            var nextTickNs = System.nanoTime()
            var attachedAtNs = 0L
            var swapErrors = 0
            var outputSurfaceLostNotified = false

            while (running.get()) {
                // 1. Drain any attach / detach commands synchronously
                while (true) {
                    val cmd = signalLock.withLock {
                        if (pendingCmds.isEmpty()) null else pendingCmds.removeFirst()
                    } ?: break

                    // Stale Attach: a later detach/release bumped the generation after this was
                    // queued (e.g. attachOutput timed out on a stalled thread and the caller fell
                    // back). Skip it so a second producer never enters the encoder surface.
                    if (cmd is PacerCmd.Attach && cmd.generation != generation) {
                        cmd.success = false
                        cmd.done.countDown()
                        continue
                    }

                    when (cmd) {
                        is PacerCmd.Attach -> {
                            // Release previous output EGLSurface first
                            if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
                                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                                EGL14.eglDestroySurface(eglDisplay, outputEglSurface)
                                outputEglSurface = EGL14.EGL_NO_SURFACE
                            }
                            currentOutSurface = null
                            outWidth = cmd.width
                            outHeight = cmd.height
                            targetFps = cmd.fps
                            steadyPacing = cmd.steady
                            activeConnId = cmd.connId
                            swapErrors = 0
                            outputSurfaceLostNotified = false
                            runCatching { st.setDefaultBufferSize(outWidth, outHeight) }

                            val cfg = eglConfig
                            val created = if (cfg != null && cmd.surface.isValid) {
                                runCatching {
                                    EGL14.eglCreateWindowSurface(
                                        eglDisplay,
                                        cfg,
                                        cmd.surface,
                                        intArrayOf(EGL14.EGL_NONE),
                                        0
                                    )
                                }.getOrDefault(EGL14.EGL_NO_SURFACE)
                            } else {
                                EGL14.EGL_NO_SURFACE
                            }

                            if (created != EGL14.EGL_NO_SURFACE &&
                                EGL14.eglMakeCurrent(eglDisplay, created, created, eglContext)
                            ) {
                                outputEglSurface = created
                                currentOutSurface = cmd.surface
                                attachedAtNs = System.nanoTime()
                                nextTickNs = attachedAtNs
                                cmd.success = true
                                SessionTimeline.state(
                                    "EGL_ATTACH",
                                    "Attached ${outWidth}x$outHeight@${targetFps}fps steady=$steadyPacing",
                                    activeConnId
                                )
                            } else {
                                if (created != EGL14.EGL_NO_SURFACE) {
                                    runCatching { EGL14.eglDestroySurface(eglDisplay, created) }
                                }
                                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                                cmd.success = false
                                SessionTimeline.err(
                                    "EGL_ATTACH",
                                    "eglCreateWindowSurface/MakeCurrent failed err=0x${Integer.toHexString(EGL14.eglGetError())}",
                                    connId = cmd.connId
                                )
                            }
                            cmd.done.countDown()
                        }

                        is PacerCmd.Detach -> {
                            val match = cmd.surface == null || currentOutSurface === cmd.surface
                            if (match && outputEglSurface != EGL14.EGL_NO_SURFACE) {
                                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                                EGL14.eglDestroySurface(eglDisplay, outputEglSurface)
                                outputEglSurface = EGL14.EGL_NO_SURFACE
                                currentOutSurface = null
                                SessionTimeline.state("EGL_DETACH", "Detached output surface (parked on pbuffer)", activeConnId)
                            }
                            cmd.success = true
                            cmd.done.countDown()
                        }
                    }
                }
                if (!running.get()) break

                // 2. Consume any newly produced VirtualDisplay GPU frame (zero-copy)
                val gotNewFrame = signalLock.withLock {
                    val had = framePending
                    framePending = false
                    had
                }
                if (gotNewFrame) {
                    runCatching {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                        hasReceivedFrame = true
                    }
                }

                // 3. If parked with no encoder surface attached, sleep until a command or new frame arrives
                if (outputEglSurface == EGL14.EGL_NO_SURFACE) {
                    signalLock.withLock {
                        if (running.get() && pendingCmds.isEmpty() && !framePending) {
                            runCatching { signalCond.await(200L, TimeUnit.MILLISECONDS) }
                        }
                    }
                    continue
                }

                // 4. Pace & blit frame to MediaCodec's EGLWindowSurface
                val nowNs = System.nanoTime()
                val frameIntervalNs = 1_000_000_000L / targetFps.coerceIn(15, 60)
                val shouldDraw = if (steadyPacing) {
                    nowNs >= nextTickNs
                } else {
                    gotNewFrame || (nowNs - nextTickNs >= AIRPLAY_IDLE_REPEAT_NS)
                }

                if (shouldDraw) {
                    val canBlitTex = hasReceivedFrame
                    val pastStartupGrace = (nowNs - attachedAtNs) >= 120_000_000L
                    if (canBlitTex || pastStartupGrace) {
                        val ptsNs = if (nowNs > lastPtsNs) nowNs else lastPtsNs + 1_000L
                        lastPtsNs = ptsNs

                        GLES20.glViewport(0, 0, outWidth, outHeight)
                        GLES20.glClearColor(0f, 0f, 0f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        if (canBlitTex) {
                            GLES20.glUseProgram(program)
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glUniform1i(uSamplerLoc, 0)
                            GLES20.glUniformMatrix4fv(uTexMatLoc, 1, false, stMatrix, 0)

                            quadPos.position(0)
                            GLES20.glEnableVertexAttribArray(aPosLoc)
                            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadPos)

                            quadTex.position(0)
                            GLES20.glEnableVertexAttribArray(aTexLoc)
                            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, quadTex)

                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                            GLES20.glDisableVertexAttribArray(aPosLoc)
                            GLES20.glDisableVertexAttribArray(aTexLoc)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                            GLES20.glUseProgram(0)
                        }

                        EGLExt.eglPresentationTimeANDROID(eglDisplay, outputEglSurface, ptsNs)
                        val swapped = EGL14.eglSwapBuffers(eglDisplay, outputEglSurface)
                        if (!swapped) {
                            swapErrors++
                            if (swapErrors == 1) {
                                SessionTimeline.err(
                                    "EGL_SWAP",
                                    "eglSwapBuffers failed err=0x${Integer.toHexString(EGL14.eglGetError())}",
                                    connId = activeConnId
                                )
                            }
                            if (swapErrors >= 5) {
                                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
                                runCatching { EGL14.eglDestroySurface(eglDisplay, outputEglSurface) }
                                outputEglSurface = EGL14.EGL_NO_SURFACE
                                currentOutSurface = null
                                if (!outputSurfaceLostNotified) {
                                    // Tell the hub once so it drops stale attach state instead
                                    // of the cast freezing silently while the pacer sits parked.
                                    outputSurfaceLostNotified = true
                                    onOutputSurfaceLost?.let { cb -> runCatching { cb() } }
                                }
                            }
                        } else {
                            swapErrors = 0
                        }
                    }

                    if (steadyPacing) {
                        nextTickNs += frameIntervalNs
                        // Prevent catch-up burst after GC/pause
                        if (nextTickNs < nowNs - frameIntervalNs) {
                            nextTickNs = nowNs + frameIntervalNs
                        }
                    } else {
                        nextTickNs = nowNs
                    }
                }

                // 5. Sleep precisely until next tick (or instant wakeup on command / AirPlay frame)
                val afterNs = System.nanoTime()
                val sleepNs = if (steadyPacing) {
                    (nextTickNs - afterNs).coerceIn(1_000_000L, frameIntervalNs)
                } else {
                    (AIRPLAY_IDLE_REPEAT_NS - (afterNs - nextTickNs)).coerceIn(1_000_000L, AIRPLAY_IDLE_REPEAT_NS)
                }
                signalLock.withLock {
                    val wakeNow = !running.get() || pendingCmds.isNotEmpty() || (!steadyPacing && framePending)
                    if (!wakeNow && sleepNs > 0L) {
                        runCatching { signalCond.awaitNanos(sleepNs) }
                    }
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("EGL_PACER", "GPU pacer initialization/runtime failed; caller will fall back", t, initConnId)
            startOk.set(false)
            // A post-init failure leaves the render thread dead; clear `running` so callers
            // fail fast instead of waiting out the attach/detach latch on every call.
            running.set(false)
            ready.countDown()
        } finally {
            // Delete GL objects FIRST, while the context is still current: after the
            // eglMakeCurrent(EGL_NO_SURFACE, EGL_NO_CONTEXT) below, glDeleteProgram and
            // glDeleteTextures would be silent no-ops and the handles would leak.
            if (program != 0) {
                runCatching { GLES20.glDeleteProgram(program) }
            }
            if (oesTexId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
            }
            if (outputEglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, outputEglSurface) }
            }
            if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, pbufferSurface) }
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
            }
            if (eglInitialized && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            runCatching { inSurf?.release() }
            runCatching { st?.setOnFrameAvailableListener(null) }
            runCatching { st?.release() }
            runCatching { frameCbThread?.quitSafely() }
            signalLock.withLock {
                while (pendingCmds.isNotEmpty()) {
                    val c = pendingCmds.removeFirst()
                    c.success = false
                    c.done.countDown()
                }
            }
            ready.countDown()
        }
    }

    private fun chooseEglConfig(display: EGLDisplay, recordable: Boolean): EGLConfig? {
        val attribs = if (recordable) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, numConfigs, 0)) {
            return null
        }
        return if (numConfigs[0] > 0) configs[0] else null
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        if (vShader == 0) return 0
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        if (fShader == 0) {
            GLES20.glDeleteShader(vShader)
            return 0
        }
        val prog = GLES20.glCreateProgram()
        if (prog == 0) {
            GLES20.glDeleteShader(vShader)
            GLES20.glDeleteShader(fShader)
            return 0
        }
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        if (linked[0] != GLES20.GL_TRUE) {
            GLES20.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) return 0
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] != GLES20.GL_TRUE) {
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun allocateFloatBuffer(coords: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(coords.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(coords)
                position(0)
            }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val AIRPLAY_IDLE_REPEAT_NS = 100_000_000L // 100 ms idle keepalive for AirPlay

        private val FULL_QUAD_COORDS = floatArrayOf(
            -1.0f, -1.0f,
            1.0f, -1.0f,
            -1.0f, 1.0f,
            1.0f, 1.0f
        )

        private val FULL_TEX_COORDS = floatArrayOf(
            0.0f, 0.0f,
            1.0f, 0.0f,
            0.0f, 1.0f,
            1.0f, 1.0f
        )

        private const val VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
                "attribute vec4 aPosition;\n" +
                "attribute vec4 aTexCoord;\n" +
                "varying vec2 vTexCoord;\n" +
                "void main() {\n" +
                "    gl_Position = aPosition;\n" +
                "    vTexCoord = (uTexMatrix * aTexCoord).xy;\n" +
                "}\n"

        private const val FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
                "precision mediump float;\n" +
                "varying vec2 vTexCoord;\n" +
                "uniform samplerExternalOES sTexture;\n" +
                "void main() {\n" +
                "    gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
                "}\n"
    }
}
