package com.entropic.cast.log

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unified single-timeline session logger (EntropicCast Spec v5 Section 10.1).
 *
 * Every event is appended to the single master log file as it happens:
 *   monotonic_ms | wall_time | session | button | conn# | dir | tag | detail
 *
 * Disk writes run on a single dedicated daemon thread so encoder, muxer, and
 * socket threads never block on storage I/O. The queue is bounded to prevent
 * unbounded memory growth under sustained storage failure.
 */
object SessionTimeline {

    enum class Dir { TX, RX, STATE, USER, ERR }

    /** Structured timeline entry stored in the bounded in-memory ring for real-time self-healing audits. */
    data class TimelineEvent(
        val seq: Long,
        val monoMs: Long,
        val wallTime: String,
        val connId: Int,
        val dir: Dir,
        val tag: String,
        val detail: String
    ) {
        fun shortDisplayLine(): String = "c$connId ${dir.name} [$tag] $detail"
    }

    private const val MAX_TS_CAPTURE_BYTES = 2 * 1024 * 1024 // 2 MB per TS connection
    private const val MAX_QUEUE_CAPACITY = 10_000
    private const val MAX_RING_EVENTS = 2_000

    private val queue = LinkedBlockingQueue<String>(MAX_QUEUE_CAPACITY)
    private val ringLock = Any()
    private val ring = ArrayDeque<TimelineEvent>(MAX_RING_EVENTS)
    private val started = AtomicBoolean(false)
    private val connSeq = AtomicInteger(0)
    private val eventCount = AtomicLong(0)
    private val droppedEvents = AtomicLong(0)
    private val wallFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val sessionFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    @Volatile private var appContext: Context? = null
    @Volatile private var fileSink: File? = null
    @Volatile var sessionId: String = "S-INIT"
        private set
    @Volatile var activeButton: String = "IDLE"
    @Volatile private var monoOriginMs: Long = 0L

    /** Optional structured hook for selective live console mirroring (wire/heal events). */
    @Volatile var onTimelineEventForUi: ((TimelineEvent) -> Unit)? = null

    /** Opt-in diagnostic flag for writing 2 MB TS dumps to /Downloads (default OFF to avoid flash I/O jitter). */
    @Volatile var tsDiskCaptureEnabled: Boolean = false

    fun init(context: Context) {
        appContext = context.applicationContext
        startInternal()
    }

    /**
     * Plain-JVM overload (audit M-9): master-log lines append to a file under [logDir] via the
     * same single writer thread instead of MediaStore, so the timeline — including honest
     * dropped-event accounting — is fully exercisable in `fun main()` tests. The Context
     * version delegates to the same [startInternal] core.
     */
    fun init(logDir: File) {
        if (!started.get()) {
            runCatching { logDir.mkdirs() }
            fileSink = File(logDir, "EntropicCast_Timeline.log")
        }
        startInternal()
    }

    private fun startInternal() {
        if (started.compareAndSet(false, true)) {
            monoOriginMs = monotonicMs()
            sessionId = synchronized(sessionFmt) { "S${sessionFmt.format(Date())}" }
            val t = Thread({ writerLoop() }, "timeline-writer").apply { isDaemon = true }
            t.start()
            record(Dir.STATE, "SESSION", "Session started id=$sessionId")
        }
    }

    fun nextConnId(): Int = connSeq.incrementAndGet()

    fun currentSeq(): Long = eventCount.get()

    /**
     * Attempt token for causal slicing (audit M-9/M-15): the timeline sequence AT CALL.
     * Capture at every launch start; the attempt's causal window is `sliceSince(token)` —
     * never a fabricated `currentSeq() - 80` window that can bleed a previous candidate's
     * events into the current attempt's evidence.
     */
    fun beginAttempt(): Long = eventCount.get()

    /** Honest attempt slice (M-15): the retained events plus explicit wrap accounting. */
    data class AttemptSlice(
        val events: List<TimelineEvent>,
        /** True when events of THIS window were already evicted from the ring — the slice is the retained tail only. */
        val wrapped: Boolean,
        /** How many events in (afterSeq, oldestRetained) were evicted before the slice was taken. */
        val lostEvents: Long
    )

    /**
     * Slices the retained events with sequence in (afterSeq, endSeq], plus HONEST wrap
     * accounting (M-15): when [afterSeq] is older than the retained history, [AttemptSlice.wrapped]
     * is set and [AttemptSlice.lostEvents] counts the evicted opening events — a silently
     * truncated (or silently empty) slice must never feed a self-heal pass.
     */
    fun attemptSlice(afterSeq: Long, endSeq: Long = Long.MAX_VALUE): AttemptSlice = synchronized(ringLock) {
        val out = ArrayList<TimelineEvent>(ring.size)
        for (e in ring) {
            if (e.seq > afterSeq && e.seq <= endSeq) out += e
        }
        val oldestRetained = ring.firstOrNull()?.seq ?: -1L
        val lost = if (endSeq > afterSeq && oldestRetained > afterSeq + 1L) {
            minOf(oldestRetained - 1L, endSeq) - afterSeq
        } else {
            0L
        }
        AttemptSlice(out, lost > 0L, lost)
    }

    /** Returns all buffered events with sequence strictly greater than [afterSeq] and <= [endSeq]. */
    fun sliceSince(afterSeq: Long, endSeq: Long = Long.MAX_VALUE): List<TimelineEvent> {
        val slice = attemptSlice(afterSeq, endSeq)
        if (slice.wrapped) {
            // Ring wraparound is EXPLICIT, never silent: the master log records that the
            // causal window was truncated before any healer audits the retained tail.
            err(
                "TIMELINE",
                "Attempt slice wrapped: ${slice.lostEvents} event(s) after seq=$afterSeq were evicted from the $MAX_RING_EVENTS-event ring before the slice was taken — the audit window is the retained tail only"
            )
        }
        return slice.events
    }

    fun recentEvents(limit: Int = 200): List<TimelineEvent> = synchronized(ringLock) {
        if (ring.isEmpty() || limit <= 0) return emptyList()
        val drop = (ring.size - limit).coerceAtLeast(0)
        if (drop == 0) ring.toList() else ring.drop(drop)
    }

    fun setButton(label: String) {
        activeButton = label
        record(Dir.USER, "BUTTON", "button=$label")
    }

    fun tx(tag: String, detail: String, connId: Int = 0) = record(Dir.TX, tag, detail, connId)
    fun rx(tag: String, detail: String, connId: Int = 0) = record(Dir.RX, tag, detail, connId)
    fun state(tag: String, detail: String, connId: Int = 0) = record(Dir.STATE, tag, detail, connId)
    fun user(tag: String, detail: String, connId: Int = 0) = record(Dir.USER, tag, detail, connId)

    fun err(tag: String, detail: String, throwable: Throwable? = null, connId: Int = 0) {
        val full = if (throwable != null) {
            "$detail | ${formatThrowable(throwable)}"
        } else {
            "$detail | thread=${Thread.currentThread().name}"
        }
        record(Dir.ERR, tag, full, connId)
    }

    fun record(dir: Dir, tag: String, detail: String, connId: Int = 0) {
        val mono = monotonicMs() - monoOriginMs
        val wall = synchronized(wallFmt) { wallFmt.format(Date()) }
        val cleanDetail = detail.replace('\n', ' ').replace('\r', ' ')
        val evt: TimelineEvent
        synchronized(ringLock) {
            val seq = eventCount.incrementAndGet()
            evt = TimelineEvent(seq, mono, wall, connId, dir, tag, cleanDetail)
            if (ring.size >= MAX_RING_EVENTS) ring.removeFirst()
            ring.addLast(evt)
        }
        val line = "$mono | $wall | $sessionId | $activeButton | c$connId | ${dir.name} | $tag | $cleanDetail"
        if (started.get()) {
            if (!queue.offer(line)) droppedEvents.incrementAndGet()
        } else {
            // Pre-init lines are ring-buffered but can never reach any master-log file —
            // count them in the dropped-events accounting instead of vanishing uncounted
            // (audit Low-25 honest-accounting gap).
            droppedEvents.incrementAndGet()
        }
        onTimelineEventForUi?.let { cb -> runCatching { cb(evt) } }
    }

    /** Formats a throwable with thread name, class, message, stack trace, and causes. */
    fun formatThrowable(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val trace = sw.toString().replace("\r\n", " <- ").replace("\n", " <- ").trim()
        return "thread=${Thread.currentThread().name} ex=${t.javaClass.name} msg=${t.message} trace=$trace"
    }

    /** Compact hex + printable ASCII dump for AirPlay 7000/7100 RX inspection. */
    fun formatHexAndText(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset, maxBytes: Int = 256): String {
        val safeOffset = offset.coerceIn(0, bytes.size)
        val available = (bytes.size - safeOffset).coerceAtLeast(0)
        val n = length.coerceAtMost(maxBytes).coerceAtMost(available).coerceAtLeast(0)
        val hex = StringBuilder(n * 3)
        val txt = StringBuilder(n)
        for (i in 0 until n) {
            val b = bytes[safeOffset + i].toInt() and 0xFF
            if (i > 0) hex.append(' ')
            hex.append("%02x".format(Locale.ROOT, b))
            txt.append(if (b in 32..126) b.toChar() else '.')
        }
        val suffix = if (length > maxBytes) " ...($length total bytes)" else ""
        return "len=$length hex=[$hex] text=[$txt]$suffix"
    }

    /** Creates a per-connection 2 MB TS capture file when [tsDiskCaptureEnabled] is enabled (NOOP by default). */
    fun openTsCapture(connId: Int, profileId: String): TsCaptureSink {
        if (!tsDiskCaptureEnabled) return TsCaptureSink.NOOP
        val ctx = appContext ?: return TsCaptureSink.NOOP
        val fileName = "EntropicCast_TS_${sessionId}_c${connId}_${profileId.replace('-', '_')}.ts"
        // Primary: scoped-storage MediaStore.Downloads (API 30+ safe)
        val mediaSink = run {
            val resolver = ctx.contentResolver
            var insertedUri: android.net.Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "video/mp2t")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@run null
                insertedUri = uri
                val out = resolver.openOutputStream(uri, "w")
                if (out == null) {
                    runCatching { resolver.delete(uri, null, null) }
                    null
                } else {
                    state("TS_CAPTURE", "Saving first ${MAX_TS_CAPTURE_BYTES}B to /Downloads/$fileName", connId)
                    TsCaptureSink("/Downloads/$fileName", out, MAX_TS_CAPTURE_BYTES, connId)
                }
            } catch (_: Throwable) {
                insertedUri?.let { runCatching { resolver.delete(it, null, null) } }
                null
            }
        }
        if (mediaSink != null) return mediaSink

        // Fallback: app-private storage
        val file = File(ctx.filesDir, fileName)
        return runCatching {
            val fos = FileOutputStream(file, false)
            state("TS_CAPTURE", "Downloads unavailable; saving first ${MAX_TS_CAPTURE_BYTES}B to ${file.absolutePath}", connId)
            TsCaptureSink(file.absolutePath, fos, MAX_TS_CAPTURE_BYTES, connId)
        }.getOrElse { t ->
            err("TS_CAPTURE", "Failed to open capture $fileName", t, connId)
            TsCaptureSink.NOOP
        }
    }

    fun totalEvents(): Long = eventCount.get()

    /** Honest-accounting accessor: events dropped from the master log so far (queue full, write failed, or pre-init). */
    fun droppedEventsCount(): Long = droppedEvents.get()

    private fun monotonicMs(): Long = runCatching { SystemClock.elapsedRealtime() }
        .getOrElse { System.nanoTime() / 1_000_000L }

    private fun writerLoop() {
        val batch = ArrayList<String>(64)
        var pendingDropped = 0L
        while (true) {
            pendingDropped = 0L
            try {
                val first = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                batch.add(first)
                queue.drainTo(batch, 127)
                val ctx = appContext
                val sink = fileSink
                if (batch.isNotEmpty()) {
                    val dropped = droppedEvents.getAndSet(0L)
                    pendingDropped = dropped
                    val text = buildString(batch.size * 128) {
                        if (dropped > 0L) {
                            val tMs = monotonicMs() - monoOriginMs
                            val wall = synchronized(wallFmt) { wallFmt.format(Date()) }
                            append(tMs).append(" | ")
                                .append(wall).append(" | ")
                                .append(sessionId).append(" | ")
                                .append(activeButton).append(" | ")
                                .append("c0 | WARN | TIMELINE | dropped=")
                                .append(dropped)
                                .append(" events (queue full, write failed, or pre-init)\n")
                        }
                        for (line in batch) {
                            append(line)
                            append('\n')
                        }
                    }
                    val written = if (ctx != null) {
                        LogManager.appendRawBatch(ctx, text)
                    } else if (sink != null) {
                        runCatching {
                            FileOutputStream(sink, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
                            true
                        }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (!written) {
                        // The failed write also lost the `dropped=N` WARN line embedded in
                        // `text`, so those queue-full events were never reported to any file:
                        // re-queue `dropped` with the batch lines. Double-reporting could only
                        // happen if that WARN text had persisted, which contradicts
                        // appendRawBatch returning false.
                        droppedEvents.addAndGet(batch.size.toLong() + dropped)
                    }
                }
                batch.clear()
            } catch (_: InterruptedException) {
                if (batch.isNotEmpty() || pendingDropped > 0L) {
                    droppedEvents.addAndGet(batch.size.toLong() + pendingDropped)
                    batch.clear()
                }
                return
            } catch (_: Throwable) {
                // R6: the honest-accounting contract (Low-25) counts EVERY lost event —
                // a Throwable mid-batch used to clear up to 128 lines with
                // droppedEvents unchanged, so a later heal audit sliced a causal window
                // that silently omitted them.
                droppedEvents.addAndGet(batch.size.toLong() + pendingDropped)
                batch.clear()
            }
        }
    }

    /** Captures up to [maxBytes] of an outbound MPEG-TS connection to disk. */
    class TsCaptureSink(
        private val targetLabel: String?,
        private val outStream: OutputStream?,
        private val maxBytes: Int,
        private val connId: Int
    ) {
        private var written = 0
        private var closed = false

        @Synchronized
        fun write(data: ByteArray, offset: Int = 0, length: Int = (data.size - offset).coerceAtLeast(0)) {
            val out = outStream ?: return
            if (closed || written >= maxBytes || length <= 0 || offset < 0 || offset >= data.size) return
            val toWrite = minOf(length, data.size - offset, maxBytes - written)
            runCatching {
                out.write(data, offset, toWrite)
                written += toWrite
                if (written >= maxBytes) {
                    close()
                }
            }.onFailure { t ->
                err("TS_CAPTURE", "Capture write error", t, connId)
                close()
            }
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            runCatching { outStream?.flush(); outStream?.close() }
            if (targetLabel != null) {
                state("TS_CAPTURE", "Closed capture $targetLabel bytes=$written", connId)
            }
        }

        companion object {
            val NOOP = TsCaptureSink(null, null, 0, 0)
        }
    }
}
