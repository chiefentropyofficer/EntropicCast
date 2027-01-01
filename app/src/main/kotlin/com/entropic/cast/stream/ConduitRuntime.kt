package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure orthogonal Control Driver interface for URL-driven receivers (Browser DOM, Cast v2 Web/Media,
 * LG webOS SSAP, Hisense VIDAA MQTT, Roku ECP, Universal QR).
 *
 * Replaces 6 copy-pasted session classes with ONE atomic [ConduitSession] state machine
 * guaranteeing graceful control-channel teardown BEFORE local media server socket close.
 */
interface ControlDriver {
    val mode: CastStreamHandler.Mode
    val tag: String
    fun open(streamUrl: String, isStillValid: () -> Boolean): Pair<Boolean, String>
    fun close()
    fun isControlAlive(): Boolean = false
}

/**
 * Unified atomic session state machine for ALL URL-driven Control Drivers paired with
 * [TestStreamServer]. Enforces:
 *  1. Idempotent `stop()` / `sendAbortToReceiver()` safe from any thread.
 *  2. Graceful close order: `driver.close()` runs FIRST while local HTTP/WS sockets are still
 *     open (preventing mid-stream TCP RST errors on TVs), THEN `server.stopServerIfGen(serverGen)`.
 */
internal class ConduitSession(
    private val server: TestStreamServer,
    private val driver: ControlDriver,
    private val serverGen: Long
) : CastStreamHandler.ManagedStream {
    override val mode: CastStreamHandler.Mode = driver.mode
    private val killed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    private val launched = AtomicBoolean(false)

    // Low-6: the launch decision and the control-channel close decision share ONE lock, so
    // stop() can never observe launched=false while the launcher sits between its
    // killed-check and the launch claim (which previously left the TV control channel
    // open after preemption).
    private val launchDecisionLock = Any()

    fun wasKilled(): Boolean = killed.get()

    /**
     * Claims the TV control-channel launch under [launchDecisionLock]. Returns false —
     * changing nothing — when a concurrent [stop] already killed the session; the caller
     * must then abort WITHOUT opening the TV control channel, because the stop side owns
     * the close decision exclusively.
     */
    fun tryMarkLaunched(): Boolean = synchronized(launchDecisionLock) {
        if (killed.get()) {
            false
        } else {
            launched.set(true)
            true
        }
    }

    override fun stop() {
        if (!killed.compareAndSet(false, true)) return
        val shouldCloseControl = synchronized(launchDecisionLock) {
            (launched.get() || driver.isControlAlive()) && abortSent.compareAndSet(false, true)
        }
        Thread({
            if (shouldCloseControl) {
                runCatching { driver.close() }
                runCatching { Thread.sleep(80L) }
            }
            server.stopServerIfGen(serverGen)
        }, "conduit-stop-${driver.tag.lowercase()}").apply { isDaemon = true; start() }
    }

    override fun sendAbortToReceiver(reason: String) {
        val shouldClose = synchronized(launchDecisionLock) {
            (launched.get() || driver.isControlAlive()) && abortSent.compareAndSet(false, true)
        }
        if (shouldClose) {
            Thread({
                SessionTimeline.state("CONDUIT_ABORT", "driver=${driver.tag} reason=$reason")
                runCatching { driver.close() }
            }, "conduit-abort-${driver.tag.lowercase()}").apply { isDaemon = true; start() }
        }
    }

    override fun isAlive(): Boolean = !killed.get() && (server.isRunning() || driver.isControlAlive())
}

/**
 * Managed stream wrapper for native OpenScreen Google Cast Streaming (`0F5096E8`) UDP AES-CTR RTP.
 */
internal class CastStreamingSession(
    private val engine: CastStreamingEngine,
    private val handler: CastStreamHandler
) : CastStreamHandler.ManagedStream {
    override val mode: CastStreamHandler.Mode = CastStreamHandler.Mode.GOOGLE_CAST
    private val killed = AtomicBoolean(false)
    private val abortSent = AtomicBoolean(false)
    private val starting = AtomicBoolean(true)

    fun wasKilled(): Boolean = killed.get()
    fun markStartFinished() { starting.set(false) }

    override fun stop() {
        starting.set(false)
        if (!killed.compareAndSet(false, true)) return
        abortSent.set(true)
        Thread({
            runCatching { engine.stop() }
        }, "cast-rtp-stop").apply { isDaemon = true; start() }
    }

    override fun sendAbortToReceiver(reason: String) {
        starting.set(false)
        if (abortSent.compareAndSet(false, true)) {
            handler.emit(ProbeLevel.INFO, "ABORT", "Fail-safe abort -> Cast Streaming 0F5096E8 ($reason)")
            Thread({
                runCatching { engine.stop() }
            }, "cast-rtp-abort").apply { isDaemon = true; start() }
        }
    }

    override fun isAlive(): Boolean = !killed.get() && (engine.isRunning() || starting.get())
}
