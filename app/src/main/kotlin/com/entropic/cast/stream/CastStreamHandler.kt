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
        AIRPLAY("AirPlay RTSP+TCP"),
        GOOGLE_CAST("Google Cast"),
        BROWSER_MSE("Browser Mirror"),
        WEBOS("LG webOS Mirror"),
        VIDAA("Hisense VIDAA"),
        ROKU("Roku ECP"),
        UNIVERSAL_BROWSER("Universal Browser (LAN URL)"),
        MIRACAST_OS("Miracast (OS)"),
        HLS("HLS cast"),
        MPEGTS("MPEG-TS"),
        AUDIT("Audit run")
    }

    /** One live cast: its mode plus everything needed to cut it off. */
    interface ManagedStream {
        val mode: Mode

        /** Cut the stream off (encoders, sockets, threads). Idempotent, prompt, any thread. */
        fun stop()

        /** True while this cast's worker threads are actually alive. */
        fun isAlive(): Boolean

        /**
         * Automated fail-safe hook invoked when the app detects this cast has
         * stopped for any reason (manual stop, kill switch, preemption, or death).
         * Implementations must be idempotent and non-blocking on the main thread.
         */
        fun sendAbortToReceiver(reason: String) {}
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
    @Volatile var onActiveModeChanged: ((Mode?) -> Unit)? = null

    /**
     * Optional app-wide fail-safe listener fired outside [lock] whenever an active
     * cast stops from the app side (manual stop, preemption, error, or prune).
     */
    @Volatile var onCastStopped: ((mode: Mode, reason: String) -> Unit)? = null

    /**
     * The one cast currently running, or null. Streams that reported death
     * are stopped and pruned outside [lock] before answering.
     */
    fun activeMode(): Mode? {
        var pruned: ManagedStream? = null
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
                pruned = live
            }
        }
        val p = pruned
        if (p != null) {
            stopDetached(p, "ended on its own")
            onActiveModeChanged?.invoke(null)
        }
        return mode
    }

    fun isRunning(mode: Mode): Boolean = activeMode() == mode

    /** The mode with a pending start between beginStart and activate, or null. */
    fun pendingMode(): Mode? = synchronized(lock) { pendingTicket?.mode }

    /** True while a cast runs or a start is between beginStart and activate. */
    fun isBusy(): Boolean = synchronized(lock) { pendingTicket != null || liveStream?.isAlive() == true }

    /**
     * Kill-before-start: detaches every live cast (and any pending start),
     * stops them outside [lock], and returns a ticket authorizing one new cast.
     * Refused (null) when a start of the SAME mode is still pending.
     */
    fun beginStart(mode: Mode, reason: String): StartTicket? {
        var refused = false
        val cancelledPending: Mode?
        val toStop: ManagedStream?
        val ticket: StartTicket?
        synchronized(lock) {
            if (pendingTicket?.mode == mode) {
                refused = true
                cancelledPending = null
                toStop = null
                ticket = null
            } else {
                cancelledPending = pendingTicket?.mode
                pendingTicket = null
                toStop = liveStream
                liveStream = null
                ticket = StartTicket(mode)
                pendingTicket = ticket
            }
        }
        if (refused) {
            emit(ProbeLevel.WARN, "MODE", "${mode.label} start already pending - refused ($reason)")
            return null
        }
        cancelledPending?.let { emit(ProbeLevel.INFO, "MODE", "Cancelling pending ${it.label} start ($reason)") }
        stopDetached(toStop, reason)
        emit(
            ProbeLevel.INFO, "MODE",
            "Registry clear (${if (toStop != null) "previous cast stopped" else "nothing was running"}) - ${mode.label} starting ($reason)"
        )
        if (toStop != null) notifyModeChanged()
        return ticket
    }

    /**
     * Registers the thread holding [ticket] as the single live cast.
     * False = superseded in the meantime; the caller must abort and start nothing.
     */
    fun activate(ticket: StartTicket, stream: ManagedStream): Boolean {
        val accepted: Boolean
        synchronized(lock) {
            if (pendingTicket !== ticket) {
                accepted = false
            } else {
                pendingTicket = null
                liveStream = stream
                accepted = true
            }
        }
        if (!accepted) {
            emit(ProbeLevel.WARN, "MODE", "${ticket.mode.label} start was superseded - thread aborts without starting")
            return false
        }
        emit(ProbeLevel.OK, "MODE", "${stream.mode.label} is now the single active cast")
        notifyModeChanged()
        return true
    }

    /** Abandons a ticket whose start never materialized (handshake failed, error). */
    fun abandon(ticket: StartTicket, reason: String) {
        val cleared = synchronized(lock) {
            if (pendingTicket !== ticket) false
            else {
                pendingTicket = null
                true
            }
        }
        if (cleared) {
            emit(ProbeLevel.WARN, "MODE", "${ticket.mode.label} start abandoned: $reason")
            notifyModeChanged()
        }
    }

    /** Stops the live cast if (and only if) it is [mode] - each button speaks to its own thread. */
    fun stopMode(mode: Mode, reason: String) {
        val cancelledPending: Boolean
        val toStop: ManagedStream?
        synchronized(lock) {
            if (pendingTicket?.mode == mode) {
                pendingTicket = null
                cancelledPending = true
            } else {
                cancelledPending = false
            }
            val live = liveStream
            if (live != null && live.mode == mode) {
                liveStream = null
                toStop = live
            } else {
                toStop = null
            }
        }
        if (cancelledPending) emit(ProbeLevel.INFO, "MODE", "Cancelled pending ${mode.label} start ($reason)")
        stopDetached(toStop, reason)
        if (cancelledPending || toStop != null) notifyModeChanged()
    }

    /** MASTER KILL SWITCH: cuts every cast the handler knows about, live or pending. */
    fun stopAll(reason: String) {
        val cancelledPending: Mode?
        val toStop: ManagedStream?
        synchronized(lock) {
            cancelledPending = pendingTicket?.mode
            pendingTicket = null
            toStop = liveStream
            liveStream = null
        }
        cancelledPending?.let { emit(ProbeLevel.INFO, "MODE", "Cancelling pending ${it.label} start ($reason)") }
        stopDetached(toStop, reason)
        if (cancelledPending != null || toStop != null) notifyModeChanged()
    }

    private fun notifyModeChanged() {
        val cur = synchronized(lock) { liveStream?.mode }
        onActiveModeChanged?.invoke(cur)
    }

    // ------------------------------------------------------------ internals

    private fun stopDetached(stream: ManagedStream?, reason: String) {
        if (stream == null) return
        emit(ProbeLevel.INFO, "MODE", "Stopping ${stream.mode.label} ($reason)")
        runCatching { stream.stop() }
            .onFailure { emit(ProbeLevel.WARN, "MODE", "${stream.mode.label} stop error: ${it.message}") }
        runCatching { stream.sendAbortToReceiver(reason) }
            .onFailure { emit(ProbeLevel.WARN, "ABORT", "${stream.mode.label} receiver abort error: ${it.message}") }
        onCastStopped?.invoke(stream.mode, reason)
    }

    fun emit(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
