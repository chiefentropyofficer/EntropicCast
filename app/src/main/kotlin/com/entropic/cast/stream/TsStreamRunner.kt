package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Profile-driven MPEG-TS HTTP streaming runner (Spec v5 Sections 9 & 10):
 */
object TsStreamRunner {

    fun serve(
        sock: Socket,
        out: OutputStream,
        isHeadOnly: Boolean,
        remote: String,
        connId: Int,
        profile: MuxProfile,
        isServerRunning: () -> Boolean,
        drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
        onLog: (ProbeLogEntry) -> Unit
    ) {
        val contentLengthLine = profile.declaredContentLengthBytes?.let { "Content-Length: $it\r\n" } ?: ""
        val header = "HTTP/1.1 200 OK\r\n" +
            "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
            "Content-Type: video/mp2t\r\n" +
            contentLengthLine +
            "Accept-Ranges: ${profile.acceptRanges}\r\n" +
            "TransferMode.dlna.org: Streaming\r\n" +
            "contentFeatures.dlna.org: ${profile.dlnaContentFeatures()}\r\n" +
            "Connection: close\r\n\r\n"

        SessionTimeline.tx("HTTP_RESP", "profile=${profile.id} remote=$remote headers=[$header]", connId)
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        if (isHeadOnly) return

        val capture = SessionTimeline.openTsCapture(connId, profile.id)
        val firstCloser = AtomicReference("unknown")
        val rxStopped = AtomicBoolean(false)

        runCatching { sock.soTimeout = 0 }

        val rxThread = Thread({
            val buf = ByteArray(1024)
            try {
                while (!rxStopped.get() && !sock.isClosed) {
                    val n = sock.getInputStream().read(buf)
                    if (n < 0) {
                        firstCloser.compareAndSet("unknown", "receiver_FIN")
                        SessionTimeline.rx("TCP_RX", "Receiver sent FIN (EOF)", connId)
                        break
                    }
                    if (n > 0) {
                        SessionTimeline.rx("TCP_RX", SessionTimeline.formatHexAndText(buf, 0, n), connId)
                    }
                }
            } catch (se: SocketException) {
                if (!rxStopped.get()) {
                    firstCloser.compareAndSet("unknown", "receiver_RST")
                    SessionTimeline.rx("TCP_RX", "Receiver socket exception: ${se.javaClass.simpleName}: ${se.message}", connId)
                }
            } catch (t: Throwable) {
                if (!rxStopped.get()) {
                    firstCloser.compareAndSet("unknown", "receiver_ERR")
                    SessionTimeline.err("TCP_RX", "Input reader error", t, connId)
                }
            }
        }, "ts-rx-c$connId").apply { isDaemon = true; start() }

        val bufferedOut = BufferedOutputStream(out, 16 * 1024)
        val countingOut = InstrumentedOutputStream(bufferedOut, capture)
        val width = 1280; val height = 720; val fps = 30
        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var muxer: MpegTsMuxer? = null

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = enc.createInputSurface()
            enc.start()

            runCatching {
                SessionTimeline.state("ENC_FMT", "profile=${profile.id} input=${codec.inputFormat} output=${codec.outputFormat}", connId)
            }

            val m = MpegTsMuxer(countingOut, profile = profile).apply { writePatAndPmt() }
            muxer = m
            val bufferInfo = MediaCodec.BufferInfo()
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val t0 = SystemClock.elapsedRealtime()
            var frameIndex = 0L
            var audioIndex = 0L
            var buffersLogged = 0
            var buffersSinceStat = 0
            var lastStatMs = t0
            var lastBytesForStat = 0L
            var lastNullsForStat = 0L
            var lastPacketsForStat = 0L
            val targetTotalBytes = profile.declaredContentLengthBytes ?: Long.MAX_VALUE

            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "MPEG_TS", "Started ${profile.id} for $remote (conn=c$connId, targetBytes=${if (profile.declareLength) targetTotalBytes else "unbounded"})"))

            var streaming = true
            while (isServerRunning() && streaming && !sock.isClosed) {
                val dueAt = profile.videoFrameDueMs(t0, frameIndex, fps)
                val waitMs = dueAt - SystemClock.elapsedRealtime()
                if (waitMs > 0) runCatching { Thread.sleep(waitMs) }
                if (!isServerRunning()) break
                frameIndex++

                val audioNowMs = SystemClock.elapsedRealtime()
                while (MpegTsMuxer.audioFrameDueMs(t0, audioIndex) <= audioNowMs) {
                    if (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE > targetTotalBytes) {
                        firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                        streaming = false; break
                    }
                    m.writeSilentAudioFrame()
                    audioIndex++
                }
                if (!streaming) break

                val canvas = inputSurface.lockHardwareCanvas()
                drawPattern(canvas, width, height, frameIndex, renderPaint)
                inputSurface.unlockCanvasAndPost(canvas)

                var drained = false
                while (!drained && streaming && isServerRunning()) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            SessionTimeline.state("ENC_FMT", "INFO_OUTPUT_FORMAT_CHANGED ${codec.outputFormat}", connId)
                        }
                        outIndex >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIndex)
                            if (outBuf != null && bufferInfo.size > 0) {
                                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                if (buffersLogged < 100) {
                                    buffersLogged++
                                    SessionTimeline.state("ENC_BUF", "#$buffersLogged flags=${bufferInfo.flags} size=${bufferInfo.size} ptsUs=${bufferInfo.presentationTimeUs} cfg=$isConfig key=$isKey", connId)
                                }
                                buffersSinceStat++

                                if (isConfig && profile.filterCodecConfig) {
                                    SessionTimeline.state("ENC_CFG", "Skipped BUFFER_FLAG_CODEC_CONFIG (${bufferInfo.size}B) for ${profile.id}", connId)
                                } else {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val nalData = ByteArray(bufferInfo.size)
                                    outBuf.get(nalData)
                                    runCatching {
                                        val estTsPackets = (nalData.size + 14 + 183) / 184 + (if (isKey) 2 else 0) + 1
                                        val estTsBytes = estTsPackets * MpegTsMuxer.TS_PACKET_SIZE
                                        if (profile.declareLength && m.totalBytesSent + estTsBytes > targetTotalBytes) {
                                            while (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= targetTotalBytes) {
                                                m.writeNullPacket()
                                            }
                                            firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                                            streaming = false
                                        } else {
                                            if (isKey) m.writePatAndPmt()
                                            m.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                            if (profile.declareLength) {
                                                val desired = profile.targetBytesForElapsedMs(SystemClock.elapsedRealtime() - t0)
                                                while (m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= desired &&
                                                    m.totalBytesSent + MpegTsMuxer.TS_PACKET_SIZE <= targetTotalBytes
                                                ) {
                                                    m.writeNullPacket()
                                                }
                                                if (m.totalBytesSent >= targetTotalBytes) {
                                                    firstCloser.compareAndSet("unknown", "sender_EOF_declared_length")
                                                    streaming = false
                                                }
                                            }
                                        }
                                        countingOut.flush()
                                    }.onFailure { t ->
                                        val prior = firstCloser.get()
                                        val expected = prior == "receiver_FIN" || prior == "receiver_RST" || !isServerRunning()
                                        firstCloser.compareAndSet("unknown", if (!isServerRunning()) "sender_stop" else "sender_write_error")
                                        if (expected) {
                                            SessionTimeline.state("TCP_TX", "Write stopped after $prior for ${profile.id}: ${t.javaClass.simpleName}: ${t.message}", connId)
                                        } else {
                                            SessionTimeline.err("TCP_TX", "Write failed for ${profile.id}", t, connId)
                                        }
                                        streaming = false
                                        drained = true
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                        }
                        outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> drained = true
                    }
                }

                val now = SystemClock.elapsedRealtime()
                val dt = now - lastStatMs
                if (dt >= 1000L) {
                    val bytesDelta = m.totalBytesSent - lastBytesForStat
                    val pktDelta = (m.totalPacketsSent - lastPacketsForStat).coerceAtLeast(1L)
                    val nullDelta = m.nullPacketsSent - lastNullsForStat
                    val mbps = (bytesDelta * 8.0) / (dt * 1000.0)
                    val nullPct = (nullDelta * 100.0) / pktDelta
                    val vPts = m.lastVideoPtsTick
                    val aPts = m.lastAudioPtsTick
                    val pcr = m.lastPcrTick
                    val maxBlockMs = countingOut.drainMaxBlockedWriteMs()

                    SessionTimeline.tx(
                        "TCP_STAT",
                        "profile=${profile.id} bytesPerSec=$bytesDelta maxBlockedWriteMs=$maxBlockMs totalBytes=${m.totalBytesSent} encBufs=$buffersSinceStat",
                        connId
                    )
                    SessionTimeline.state(
                        "MUX_STAT",
                        "profile=${profile.id} pcr=$pcr vPts=$vPts aPts=$aPts vMinusPcr=${vPts - pcr} aMinusPcr=${aPts - pcr} vMinusA=${vPts - aPts} nullPct=${"%.1f".format(Locale.US, nullPct)} rateMbps=${"%.2f".format(Locale.US, mbps)}",
                        connId
                    )
                    lastStatMs = now
                    lastBytesForStat = m.totalBytesSent
                    lastNullsForStat = m.nullPacketsSent
                    lastPacketsForStat = m.totalPacketsSent
                    buffersSinceStat = 0
                }
            }
            if (firstCloser.get() == "sender_EOF_declared_length" || !isServerRunning()) {
                runCatching { bufferedOut.flush() }
            }
            if (!isServerRunning()) firstCloser.compareAndSet("unknown", "sender_stop")
        } catch (t: Throwable) {
            firstCloser.compareAndSet("unknown", "sender_exception")
            SessionTimeline.err("MPEG_TS", "Stream ended (${profile.id}, $remote)", t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "MPEG_TS", "${profile.id} ended ($remote): ${t.javaClass.simpleName}: ${t.message}"))
        } finally {
            rxStopped.set(true)
            runCatching { rxThread.interrupt() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            capture.close()
            SessionTimeline.state("TCP_CLOSE", "profile=${profile.id} firstCloser=${firstCloser.get()} totalBytes=${muxer?.totalBytesSent ?: 0} nullPkts=${muxer?.nullPacketsSent ?: 0}", connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "MPEG_TS", "${profile.id} stopped (closer=${firstCloser.get()}, sent=${muxer?.totalBytesSent ?: 0}B)"))
        }
    }

    /** Wraps the socket stream to record first-2-MB capture and worst blocked write latency. */
    private class InstrumentedOutputStream(
        private val delegate: OutputStream,
        private val capture: SessionTimeline.TsCaptureSink
    ) : OutputStream() {
        @Volatile private var maxBlockedMs = 0L

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            capture.write(b, off, len)
            val t0 = SystemClock.elapsedRealtime()
            delegate.write(b, off, len)
            val dt = SystemClock.elapsedRealtime() - t0
            if (dt > maxBlockedMs) maxBlockedMs = dt
        }

        override fun flush() {
            val t0 = SystemClock.elapsedRealtime()
            delegate.flush()
            val dt = SystemClock.elapsedRealtime() - t0
            if (dt > maxBlockedMs) maxBlockedMs = dt
        }

        fun drainMaxBlockedWriteMs(): Long {
            val v = maxBlockedMs
            maxBlockedMs = 0L
            return v
        }
    }
}
