package com.entropic.cast.stream

import android.os.SystemClock
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * Dedicated TCP 7100 writer thread with a bounded 2-frame drop-to-next-IDR queue (D5).
 * Owns every buffer passed to [enqueue] and always returns it to [pool].
 */
internal class AirPlayMirrorWriter(
    private val out: OutputStream,
    private val pool: SessionBufferPool,
    private val connId: Int,
    private val stopFlag: AtomicBoolean,
    private val onWriteError: (Throwable) -> Unit,
    private val maxPendingVideo: Int = MAX_PENDING_VIDEO,
    private val payloadCipher: ((ByteArray, Int, Int) -> Unit)? = null
) {
    private val queueCap: Int = maxPendingVideo.coerceIn(1, 6)

    private class Frame(
        val buf: ByteArray,
        val len: Int,
        val type: Int,
        val isKey: Boolean
    )

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val queue = ArrayDeque<Frame>()
    private var pendingVideoFrames = 0
    private var waitingForIdr = false
    @Volatile private var closing = false
    @Volatile private var failed = false

    val totalPacketsSent = AtomicLong(0L)
    val totalBytesSent = AtomicLong(0L)
    val videoFramesSent = AtomicLong(0L)
    val keyframesSent = AtomicLong(0L)
    val heartbeatsSent = AtomicLong(0L)
    val droppedPackets = AtomicLong(0L)
    private val windowMaxWriteMs = AtomicLong(0L)
    private val sessionMaxWriteMs = AtomicLong(0L)

    private val writerThread = Thread(::runLoop, "airplay-7100-tx-c$connId").apply {
        isDaemon = true
    }

    fun start() {
        writerThread.start()
    }

    fun isFailed(): Boolean = failed

    fun drainWindowMaxWriteMs(): Long = windowMaxWriteMs.getAndSet(0L)

    fun getSessionMaxWriteMs(): Long = sessionMaxWriteMs.get()

    /** Takes ownership of [buf] regardless of return value (returns it to [pool] on drop or after write). */
    fun enqueue(buf: ByteArray, len: Int, type: Int, isKey: Boolean): Boolean {
        lock.lock()
        try {
            if (closing || failed || stopFlag.get()) {
                pool.release(buf)
                return false
            }
            when (type) {
                AirPlayPacketFramer.PAYLOAD_TYPE_CODEC_DATA -> {
                    dropQueuedVideoLocked()
                    queue.addLast(Frame(buf, len, type, isKey = false))
                    notEmpty.signalAll()
                    return true
                }
                AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT -> {
                    if (hasQueuedHeartbeatLocked()) {
                        pool.release(buf)
                        return false
                    }
                    queue.addLast(Frame(buf, len, type, isKey = false))
                    notEmpty.signalAll()
                    return true
                }
                AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO -> {
                    if (waitingForIdr && !isKey) {
                        droppedPackets.incrementAndGet()
                        pool.release(buf)
                        return false
                    }
                    if (isKey) {
                        waitingForIdr = false
                        while (pendingVideoFrames >= queueCap) {
                            if (!evictOldestVideoLocked()) break
                        }
                    } else if (pendingVideoFrames >= queueCap) {
                        waitingForIdr = true
                        droppedPackets.incrementAndGet()
                        pool.release(buf)
                        return false
                    }
                    queue.addLast(Frame(buf, len, type, isKey))
                    pendingVideoFrames++
                    notEmpty.signalAll()
                    return true
                }
                else -> {
                    queue.addLast(Frame(buf, len, type, isKey))
                    notEmpty.signalAll()
                    return true
                }
            }
        } finally {
            lock.unlock()
        }
    }

    /**
     * Signals the writer to stop after any in-flight write completes.
     * Only invokes [onForceClose] if the socket write does not return within [graceMs].
     */
    fun closeAndJoin(graceMs: Long = 800L, onForceClose: () -> Unit) {
        lock.lock()
        try {
            closing = true
            clearQueueLocked()
            notEmpty.signalAll()
        } finally {
            lock.unlock()
        }
        try {
            writerThread.join(graceMs)
        } catch (_: InterruptedException) {
            // Still ensure any wedged socket write is broken below.
        }
        if (writerThread.isAlive) {
            onForceClose()
            runCatching { writerThread.join(FORCE_JOIN_MS) }
        }
    }

    private fun runLoop() {
        while (true) {
            val frame: Frame
            lock.lock()
            try {
                while (queue.isEmpty() && !closing && !failed) {
                    try {
                        notEmpty.await()
                    } catch (_: InterruptedException) {
                        if (closing || failed) {
                            clearQueueLocked()
                            return
                        }
                    }
                }
                if (closing || failed) {
                    clearQueueLocked()
                    return
                }
                frame = queue.removeFirst()
                if (frame.type == AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO) {
                    pendingVideoFrames--
                }
            } finally {
                lock.unlock()
            }

            try {
                if (payloadCipher != null &&
                    frame.type == AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO &&
                    frame.len > AirPlayPacketFramer.HEADER_SIZE
                ) {
                    payloadCipher.invoke(
                        frame.buf,
                        AirPlayPacketFramer.HEADER_SIZE,
                        frame.len - AirPlayPacketFramer.HEADER_SIZE
                    )
                }
                val wStart = SystemClock.elapsedRealtime()
                out.write(frame.buf, 0, frame.len)
                out.flush()
                val wMs = SystemClock.elapsedRealtime() - wStart
                updateMax(windowMaxWriteMs, wMs)
                updateMax(sessionMaxWriteMs, wMs)
                totalPacketsSent.incrementAndGet()
                totalBytesSent.addAndGet(frame.len.toLong())
                when (frame.type) {
                    AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO -> {
                        videoFramesSent.incrementAndGet()
                        if (frame.isKey) keyframesSent.incrementAndGet()
                    }
                    AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT -> {
                        heartbeatsSent.incrementAndGet()
                    }
                }
            } catch (t: Throwable) {
                val expectedStop = closing || stopFlag.get()
                if (!expectedStop) {
                    failed = true
                    stopFlag.set(true)
                    lock.lock()
                    try {
                        clearQueueLocked()
                        notEmpty.signalAll()
                    } finally {
                        lock.unlock()
                    }
                    onWriteError(t)
                }
                return
            } finally {
                pool.release(frame.buf)
            }
        }
    }

    private fun hasQueuedHeartbeatLocked(): Boolean {
        val it = queue.iterator()
        while (it.hasNext()) {
            if (it.next().type == AirPlayPacketFramer.PAYLOAD_TYPE_HEARTBEAT) return true
        }
        return false
    }

    private fun dropQueuedVideoLocked() {
        val it = queue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.type == AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO) {
                it.remove()
                pendingVideoFrames--
                droppedPackets.incrementAndGet()
                pool.release(f.buf)
            }
        }
    }

    private fun evictOldestVideoLocked(): Boolean {
        val it = queue.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (f.type == AirPlayPacketFramer.PAYLOAD_TYPE_VIDEO) {
                it.remove()
                pendingVideoFrames--
                droppedPackets.incrementAndGet()
                pool.release(f.buf)
                return true
            }
        }
        return false
    }

    private fun clearQueueLocked() {
        while (!queue.isEmpty()) {
            pool.release(queue.removeFirst().buf)
        }
        pendingVideoFrames = 0
    }

    private fun updateMax(target: AtomicLong, value: Long) {
        while (true) {
            val cur = target.get()
            if (value <= cur || target.compareAndSet(cur, value)) return
        }
    }

    companion object {
        private const val MAX_PENDING_VIDEO = 2
        private const val FORCE_JOIN_MS = 300L
    }
}
