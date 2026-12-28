package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry

/**
 * Central registry and kill switch for every cast stream in the app.
 *
 * Contract (all enforced under one lock, so it holds under double-taps and
 * racing button presses):
 *
 *  1. ONE live cast at a time. [beginStart] destroys every existing cast
 *     BEFORE the new one is authorized, so a duplicate cast thread can never
 *     come to life while an old one is still running.
 *  2. Starting is a two-phase commit: [beginStart] returns a [StartTicket]
 *     that authorizes exactly one new cast thread; [activate] registers the
 *     live stream. If anything happens in between (another start, a stop,
 *     the master kill switch), the ticket is stale, [activate] returns false
 *     and the losing thread must abort WITHOUT starting any encoder or socket.
 *  3. Every [ManagedStream.stop] must be idempotent and callable from any
 *     thread - including BEFORE the stream's start() has run (the killed
 *     latch pattern the sessions in CastLauncher implement).
 *  4. The registry self-heals: streams that die on their own (link loss,
 *     receiver hangup, finished audit) are pruned on the next state query.
 */
class CastStreamHandler(private val onLog: (ProbeLogEntry) -> Unit) {

    /** Every cast mode governed by the handler; all cast buttons route through it. */
    enum class Mode(val label: String) {
        AIRPLAY("AirPlay RTSP+UDP"),
        HLS("HLS cast"),
        MPEGTS_SIZED("TS-SIZED"),
        MPEGTS_TIMED("TS-TIMED"),
        AUDIT("Audit run")
    }

    /** One live cast: its mode plus everything needed to cut it off. */
    interface ManagedStream {
        val mode: Mode

        /** Cut the stream off (encoders, sockets, threads). Idempotent, prompt, any thread. */
        fun stop()

        /** True while this cast's worker threads are actually alive. */
        fun isAlive(): Boolean
    }

    /**
     * Authorization for exactly one new cast thread. Only valid while the
     * handler still knows about it; if another start, any stop or the master
     * kill switch intervenes, [stillValid] turns false and [activate] refuses.
     */
    inner class StartTicket internal constructor(val mode: Mode) {
        val stillValid: Boolean get() = synchronized(lock) { pendingTicket === this }
    }

    private val lock = Any()
    private var liveStream: ManagedStream? = null
    private var pendingTicket: StartTicket? = null

    /** Fires on the calling thread whenever the live cast appears or disappears. */
    var onActiveModeChanged: ((Mode?) -> Unit)? = null

    /**
     * The one cast currently running, or null. Streams that reported death
     * are pruned (with a log line) before answering.
     */
    fun activeMode(): Mode? {
        var pruned: Mode? = null
        val mode: Mode?
        synchronized(lock) {
            val live = liveStream
            if (live == null) {
                mode = null
            } else if (live.isAlive()) {
                mode = live.mode
            } else {
                mode = null
                liveStream = null
                pruned = live.mode
            }
        }
        if (pruned != null) {
            emit(ProbeLevel.INFO, "MODE", "$pruned ended on its own - handler pruned it")
            onActiveModeChanged?.invoke(null)
        }
        return mode
    }

    fun isRunning(mode: Mode): Boolean = activeMode() == mode

    /** True while a cast runs or a start is between beginStart and activate. */
    fun isBusy(): Boolean = synchronized(lock) { pendingTicket != null || liveStream?.isAlive() == true }

    /**
     * Kill-before-start: destroys every live cast (and any pending start),
     * then returns a ticket authorizing exactly one new cast thread.
     * Refused (null) when a start of the SAME mode is still pending, so a
     * double-tap can never spawn duplicate cast threads.
     */
    fun beginStart(mode: Mode, reason: String): StartTicket? {
        var killedAny = false
        val ticket: StartTicket
        synchronized(lock) {
            if (pendingTicket?.mode == mode) {
                emit(ProbeLevel.WARN, "MODE", "${mode.label} start already pending - refused ($reason)")
                return null
            }
            killedAny = killLocked(reason)
            ticket = StartTicket(mode)
            pendingTicket = ticket
            emit(
                ProbeLevel.INFO, "MODE",
                "Registry clear (${if (killedAny) "previous cast stopped" else "nothing was running"}) - ${mode.label} starting ($reason)"
            )
        }
        if (killedAny) onActiveModeChanged?.invoke(null)
        return ticket
    }

    /**
     * Registers the thread holding [ticket] as the single live cast.
     * False = superseded in the meantime; the caller must abort and start nothing.
     */
    fun activate(ticket: StartTicket, stream: ManagedStream): Boolean {
        synchronized(lock) {
            if (pendingTicket !== ticket) {
                emit(ProbeLevel.WARN, "MODE", "${ticket.mode.label} start was superseded - thread aborts without starting")
                return false
            }
            pendingTicket = null
            liveStream = stream
            emit(ProbeLevel.OK, "MODE", "${stream.mode.label} is now the single active cast")
        }
        onActiveModeChanged?.invoke(stream.mode)
        return true
    }

    /** Abandons a ticket whose start never materialized (handshake failed, error). */
    fun abandon(ticket: StartTicket, reason: String) {
        synchronized(lock) {
            if (pendingTicket !== ticket) return
            pendingTicket = null
            emit(ProbeLevel.WARN, "MODE", "${ticket.mode.label} start abandoned: $reason")
        }
    }

    /** Stops the live cast if (and only if) it is [mode] - each button speaks to its own thread. */
    fun stopMode(mode: Mode, reason: String) {
        var stoppedAny = false
        synchronized(lock) {
            stoppedAny = stopLocked(mode, reason)
        }
        if (stoppedAny) onActiveModeChanged?.invoke(null)
    }

    /** MASTER KILL SWITCH: cuts every cast the handler knows about, live or pending. */
    fun stopAll(reason: String) {
        var stoppedAny = false
        synchronized(lock) {
            stoppedAny = killLocked(reason)
        }
        if (stoppedAny) onActiveModeChanged?.invoke(null)
    }

    // ------------------------------------------------------------ internals

    /** Stops the live stream of [mode] and cancels its pending start. Caller holds [lock]. */
    private fun stopLocked(mode: Mode, reason: String): Boolean {
        var acted = false
        if (pendingTicket?.mode == mode) {
            pendingTicket = null
            acted = true
            emit(ProbeLevel.INFO, "MODE", "Cancelled pending ${mode.label} start ($reason)")
        }
        val live = liveStream ?: return acted
        if (live.mode != mode) return acted
        liveStream = null
        emit(ProbeLevel.INFO, "MODE", "Stopping ${live.mode.label} ($reason)")
        runCatching { live.stop() }.onFailure { emit(ProbeLevel.WARN, "MODE", "${live.mode.label} stop error: ${it.message}") }
        return true
    }

    /** Stops the live stream and invalidates any pending start. Caller holds [lock]. */
    private fun killLocked(reason: String): Boolean {
        pendingTicket?.let { emit(ProbeLevel.INFO, "MODE", "Cancelling pending ${it.mode.label} start ($reason)") }
        pendingTicket = null
        val live = liveStream ?: return false
        liveStream = null
        emit(ProbeLevel.INFO, "MODE", "Stopping ${live.mode.label} ($reason)")
        runCatching { live.stop() }.onFailure { emit(ProbeLevel.WARN, "MODE", "${live.mode.label} stop error: ${it.message}") }
        return true
    }

    fun emit(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
