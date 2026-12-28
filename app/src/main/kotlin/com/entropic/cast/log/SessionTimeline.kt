package com.entropic.cast.log

import android.content.Context
import android.os.Environment
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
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
 * Nothing is dropped from the timeline; the on-screen log and summaries are
 * views of this stream. Disk writes run on a single dedicated daemon thread
 * so encoder, muxer, and socket threads never block on storage I/O.
 */
object SessionTimeline {

    enum class Dir { TX, RX, STATE, USER, ERR }

    private const val MAX_TS_CAPTURE_BYTES = 2 * 1024 * 1024 // 2 MB per TS connection

    private val queue = LinkedBlockingQueue<String>()
    private val started = AtomicBoolean(false)
    private val connSeq = AtomicInteger(0)
    private val eventCount = AtomicLong(0)
    private val wallFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val sessionFmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    @Volatile private var appContext: Context? = null
    @Volatile var sessionId: String = "S-INIT"
        private set
    @Volatile var activeButton: String = "IDLE"
    @Volatile private var monoOriginMs: Long = 0L

    /** Optional hook invoked on the caller thread for live UI mirroring. */
    @Volatile var onEventForUi: ((String) -> Unit)? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        if (started.compareAndSet(false, true)) {
            monoOriginMs = monotonicMs()
            sessionId = "S${sessionFmt.format(Date())}"
            val t = Thread({ writerLoop() }, "timeline-writer").apply { isDaemon = true }
            t.start()
            record(Dir.STATE, "SESSION", "Session started id=$sessionId")
        }
    }

    fun nextConnId(): Int = connSeq.incrementAndGet()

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
        val line = "$mono | $wall | $sessionId | $activeButton | c$connId | ${dir.name} | $tag | $cleanDetail"
        eventCount.incrementAndGet()
        if (started.get()) {
            queue.offer(line)
        }
        onEventForUi?.invoke(line)
    }

    /** Formats a throwable with thread name, class, message, stack trace, and causes. */
    fun formatThrowable(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        val trace = sw.toString().replace("\r\n", " <- ").replace("\n", " <- ").trim()
        return "thread=${Thread.currentThread().name} ex=${t.javaClass.name} msg=${t.message} trace=$trace"
    }

    /** Compact hex + printable ASCII dump for AirPlay 7000/7100 RX inspection. */
    fun formatHexAndText(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size, maxBytes: Int = 256): String {
        val n = length.coerceAtMost(maxBytes).coerceAtLeast(0)
        val hex = StringBuilder(n * 3)
        val txt = StringBuilder(n)
        for (i in 0 until n) {
            val b = bytes[offset + i].toInt() and 0xFF
            if (i > 0) hex.append(' ')
            hex.append("%02x".format(b))
            txt.append(if (b in 32..126) b.toChar() else '.')
        }
        val suffix = if (length > maxBytes) " ...(+$length total)" else ""
        return "len=$length hex=[$hex] text=[$txt]$suffix"
    }

    /** Creates a per-connection 2 MB TS capture file matching the timeline connId. */
    fun openTsCapture(connId: Int, profileId: String): TsCaptureSink {
        val ctx = appContext ?: return TsCaptureSink.NOOP
        val fileName = "EntropicCast_TS_${sessionId}_c${connId}_${profileId.replace('-', '_')}.ts"
        val dir = runCatching {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dl != null && (dl.exists() || dl.mkdirs()) && dl.canWrite()) dl else ctx.filesDir
        }.getOrDefault(ctx.filesDir)
        val file = File(dir, fileName)
        return runCatching {
            val fos = FileOutputStream(file, false)
            state("TS_CAPTURE", "Saving first ${MAX_TS_CAPTURE_BYTES}B to ${file.absolutePath}", connId)
            TsCaptureSink(file, fos, MAX_TS_CAPTURE_BYTES, connId)
        }.getOrElse { t ->
            err("TS_CAPTURE", "Failed to open capture $fileName", t, connId)
            TsCaptureSink.NOOP
        }
    }

    fun totalEvents(): Long = eventCount.get()

    private fun monotonicMs(): Long = runCatching { SystemClock.elapsedRealtime() }
        .getOrElse { System.nanoTime() / 1_000_000L }

    private fun writerLoop() {
        val batch = ArrayList<String>(64)
        while (true) {
            try {
                val first = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                batch.add(first)
                queue.drainTo(batch, 127)
                val ctx = appContext
                if (ctx != null && batch.isNotEmpty()) {
                    val text = buildString(batch.size * 128) {
                        for (line in batch) {
                            append(line)
                            append('\n')
                        }
                    }
                    LogManager.appendRawBatch(ctx, text)
                }
                batch.clear()
            } catch (_: InterruptedException) {
                return
            } catch (_: Throwable) {
                batch.clear()
            }
        }
    }

    /** Captures up to [maxBytes] of an outbound MPEG-TS connection to disk. */
    class TsCaptureSink(
        private val file: File?,
        private val fos: FileOutputStream?,
        private val maxBytes: Int,
        private val connId: Int
    ) {
        private var written = 0
        private var closed = false

        @Synchronized
        fun write(data: ByteArray, offset: Int = 0, length: Int = data.size) {
            val out = fos ?: return
            if (closed || written >= maxBytes || length <= 0) return
            val toWrite = minOf(length, maxBytes - written)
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
            runCatching { fos?.flush(); fos?.close() }
            if (file != null) {
                state("TS_CAPTURE", "Closed capture ${file.name} bytes=$written", connId)
            }
        }

        companion object {
            val NOOP = TsCaptureSink(null, null, 0, 0)
        }
    }
}
