package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Universal Stream Server for EntropicCast:
 * HLS Live Streaming Server (/live.m3u8 + /segment_X.ts) with strict 30 FPS wall-clock frame pacing
 * and 30-segment buffer retention for Stagefright / Andowl Q-173.
 */
class TestStreamServer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private val hlsActive = AtomicBoolean(false)

    /** True while an HLS encoder thread owns a MediaCodec instance (release grace guard). */
    @Volatile private var hlsEncoderAlive = false

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile var localPort: Int = 8088
    private set

    @Volatile private var frameSeq = 0L
    @Volatile private var hlsSeq = 0
    private val hlsSegments = ConcurrentHashMap<Int, ByteArray>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun isRunning(): Boolean = running.get()

    fun startServer(port: Int = 8088): String {
        if (running.getAndSet(true)) return getLocalIpAddress()
        localPort = port
        hlsSeq = 0          // fresh session: a restarting receiver must never be
        hlsSegments.clear() // served stale segments from a previous session
        executor.execute {
            try {
                val ss = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(port)) }
                serverSocket = ss
                log(ProbeLevel.OK, "HTTP_SRV", "Stream server listening on port $localPort")
                while (running.get()) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    executor.execute { handleClient(client) }
                }
            } catch (t: Throwable) {
                if (running.get()) log(ProbeLevel.FAIL, "HTTP_SRV", "Server error: ${t.message}")
            } finally {
                running.set(false); runCatching { serverSocket?.close() }; serverSocket = null
            }
        }
        return getLocalIpAddress()
    }

    fun stopServer() {
        hlsActive.set(false)
        if (!running.getAndSet(false)) return // already stopped - nothing to log or close
        runCatching { serverSocket?.close() }; serverSocket = null
        log(ProbeLevel.INFO, "HTTP_SRV", "Stream server stopped")
    }

    /**
     * Stop the receiver side of the current DLNA cast. Runs on the executor:
     * the stop button reaches here on the UI thread, and network I/O there dies
     * as NetworkOnMainThreadException whose message is null - WS6 field logs
     * showed "[FAIL] SOAP: Stop error: null" and the receiver was never stopped
     * (HLS kept playing, MPEG-TS stayed on its buffer screen).
     */
    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099) {
        executor.execute {
            postSoap("http://$targetHost:$targetPort/AVTransport/control", "urn:schemas-upnp-org:service:AVTransport:1#Stop", STOP_SOAP, "Stop")
        }
    }

    fun pushDlnaTestCast(targetHost: String, targetPort: Int = 60099, mode: String = "hls", onDone: (Boolean, String) -> Unit) {
        executor.execute {
            val phoneIp = getLocalIpAddressForTarget(targetHost)
            if (phoneIp.isBlank()) {
                log(ProbeLevel.FAIL, "DLNA_CAST", "Could not determine local phone IP on Wi-Fi link")
                onDone(false, "No local IP"); return@execute
            }
            log(ProbeLevel.INFO, "DLNA_CAST", "URL host $phoneIp picked for target subnet $targetHost")
            if (!running.get()) { startServer(localPort); Thread.sleep(200) }
            if (mode == "hls" && !hlsActive.get()) startHlsEncoder()
            // Wait for the live-start window before pointing the renderer at us:
            // a playlist that lists only segment_1 makes players join at the very
            // live edge and starve ("casts ~50 frames then buffers").
            var waited = 0; while (mode == "hls" && hlsSeq < LIVE_START_SEGMENTS && waited++ < WAIT_STEPS_BUDGET) Thread.sleep(100)
            val path = when (mode) { "hls" -> "/live.m3u8"; "ts" -> "/stream.ts"; else -> "/photo.jpg" }
            val mime = when (mode) { "hls" -> "application/vnd.apple.mpegurl"; "ts" -> "video/mp2t"; else -> "image/jpeg" }
            val itemClass = if (mode == "photo") "object.item.imageItem.photo" else "object.item.videoItem"
            val dlnaProfile = if (mode == "photo") "http-get:*:$mime:DLNA.ORG_PN=JPEG_LARGE;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            else "http-get:*:$mime:DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01500000000000000000000000000000"
            val streamUrl = "http://$phoneIp:$localPort$path"
            val ctrlUrl = "http://$targetHost:$targetPort/AVTransport/control"

            log(ProbeLevel.STEP, "DLNA_CAST", "Initiating DLNA test cast (mode=$mode) -> $ctrlUrl ($streamUrl)")
            val didl = """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_1" parentID="0" restricted="1"&gt;&lt;dc:title&gt;EntropicCast Live&lt;/dc:title&gt;&lt;upnp:class&gt;$itemClass&lt;/upnp:class&gt;&lt;res protocolInfo="$dlnaProfile"&gt;$streamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""

            val setUriSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>$streamUrl</CurrentURI><CurrentURIMetaData>$didl</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
            // WS6: right after a long mirror session the dongle can refuse new
            // DLNA sessions for a while (12:29-12:31: four SetAVTransportURI
            // failures in a row). Bounded retry self-heals transient refusals and
            // logs every attempt; abort if this cast was stopped while waiting.
            var uriOk = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", setUriSoap, "SetAVTransportURI")
            var uriAttempt = 1
            while (!uriOk && uriAttempt < 3) {
                log(ProbeLevel.WARN, "SOAP", "SetAVTransportURI attempt $uriAttempt failed - receiver busy? retry ${uriAttempt + 1}/3 in 5s")
                Thread.sleep(5000)
                if (!running.get()) { onDone(false, "SetAVTransportURI aborted - cast stopped while retrying"); return@execute }
                uriOk = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI", setUriSoap, "SetAVTransportURI")
                uriAttempt++
            }
            if (!uriOk) {
                onDone(false, "SetAVTransportURI failed after $uriAttempt attempt(s) - receiver may still be tearing down; wait a minute")
                return@execute
            }
            Thread.sleep(300)
            val playSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""
            val okPlay = postSoap(ctrlUrl, "urn:schemas-upnp-org:service:AVTransport:1#Play", playSoap, "Play")
            onDone(okPlay, if (okPlay) "DLNA Cast active ($mode)" else "Play command rejected")
        }
    }

    private fun startHlsEncoder() {
        if (hlsActive.getAndSet(true)) return
        executor.execute {
            log(ProbeLevel.STEP, "HLS", "Starting live HLS 2-second segment generator with 30fps pacing & monotonic PTS...")
            val width = 1280; val height = 720; val fps = 30
            val segmentDurationSec = 2
            val framesPerSegment = fps * segmentDurationSec
            var codec: MediaCodec? = null
            var inputSurface: Surface? = null

            try {
                // Mode-switch grace: wait out a previous encoder thread that is still
                // releasing its MediaCodec, so two encoder instances never overlap.
                var waitedMs = 0
                while (hlsEncoderAlive && waitedMs < 3000) { Thread.sleep(100); waitedMs += 100 }
                if (hlsEncoderAlive) log(ProbeLevel.WARN, "HLS", "Previous encoder still releasing after 3s - starting anyway")
                hlsEncoderAlive = true

                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, segmentDurationSec)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                inputSurface = codec.createInputSurface()
                codec.start()

                val bufferInfo = MediaCodec.BufferInfo()
                var localSeq = 0L
                var globalVideoPts = 0L
                var globalAudioPtsF = 0L // exact accumulator, carried across segments sub-tick exact
                var globalCcVideo = 0
                var globalCcAudio = 0
                val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
                // Absolute wall-clock pacing: frame N is due at t0 + N*(1000/fps).
                // Relative per-frame sleeps drift long whenever encode+drain exceed
                // 33ms, so segments take >2.0s while the playlist says 2.0 - the
                // receiver catches the live edge and buffers forever.
                val frameDueMs = 1000L / fps
                val t0 = SystemClock.elapsedRealtime()
                var frameIndex = 0L
                // Audio is paced on the same wall-clock anchor, decoupled from the
                // 30 fps video count: 43.0664 frames/s (1024 samples @ 44.1 kHz).
                var audioIndex = 0L

                while (running.get() && hlsActive.get()) {
                    val segStream = ByteArrayOutputStream()
                    val muxer = MpegTsMuxer(
                        segStream,
                        initialVideoPts = globalVideoPts,
                        initialAudioPtsF = globalAudioPtsF,
                        initialCcVideo = globalCcVideo,
                        initialCcAudio = globalCcAudio
                    ).apply { writePatAndPmt() }

                    for (f in 0 until framesPerSegment) {
                        val dueAt = t0 + frameIndex * frameDueMs
                        val waitMs = dueAt - SystemClock.elapsedRealtime()
                        if (waitMs > 0) Thread.sleep(waitMs)
                        frameIndex++
                        // Emit every silent audio frame whose absolute due time has
                        // passed: 1.4355 audio frames per video frame on average,
                        // automatic catch-up after an encoder stall, never ahead of
                        // real time (due times come from the frame index, not sleeps).
                        val audioNowMs = SystemClock.elapsedRealtime()
                        while (MpegTsMuxer.audioFrameDueMs(t0, audioIndex) <= audioNowMs) {
                            muxer.writeSilentAudioFrame()
                            audioIndex++
                        }
                        localSeq++
                        val canvas = inputSurface.lockHardwareCanvas()
                        drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                        inputSurface.unlockCanvasAndPost(canvas)

                        var drained = false
                        while (!drained) {
                            val outIndex = codec.dequeueOutputBuffer(bufferInfo, 5_000)
                            if (outIndex >= 0) {
                                val outBuf = codec.getOutputBuffer(outIndex)
                                if (outBuf != null && bufferInfo.size > 0) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val nalData = ByteArray(bufferInfo.size)
                                    outBuf.get(nalData)
                                    val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                    if (isKey) muxer.writePatAndPmt()
                                    muxer.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                }
                                codec.releaseOutputBuffer(outIndex, false)
                            } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) { drained = true }
                        }
                    }

                    globalVideoPts = muxer.currentVideoPts
                    globalAudioPtsF = muxer.currentAudioPtsF
                    globalCcVideo = muxer.currentCcVideo
                    globalCcAudio = muxer.currentCcAudio

                    val segBytes = segStream.toByteArray()
                    val curSeq = ++hlsSeq
                    hlsSegments[curSeq] = segBytes
                    if (hlsSegments.size > 30) hlsSegments.remove(curSeq - 30)
                    log(ProbeLevel.OK, "HLS", "Generated segment_$curSeq.ts (${segBytes.size}B, PTS: $globalVideoPts)")
                }
            } catch (t: Throwable) {
                log(ProbeLevel.FAIL, "HLS", "HLS Generator error: ${t.message}")
            } finally {
                runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { inputSurface?.release() }
                hlsActive.set(false)
                hlsEncoderAlive = false
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 8000; sock.tcpNoDelay = true
            val reader = sock.getInputStream().bufferedReader(Charsets.US_ASCII)
            val reqLine = reader.readLine() ?: return
            val remote = sock.inetAddress?.hostAddress ?: "unknown"
            val isHead = reqLine.startsWith("HEAD", ignoreCase = true)
            log(ProbeLevel.OK, "HTTP_SRV", "Client $remote requested: $reqLine")
            while (true) { val x = reader.readLine() ?: break; if (x.isEmpty()) break; log(ProbeLevel.INFO, "HTTP_HDR", x) }
            val out = sock.getOutputStream()
            when {
                reqLine.contains("/live.m3u8") -> serveHlsPlaylist(out)
                reqLine.contains("/segment_") -> serveHlsSegment(reqLine, out, isHead)
                reqLine.contains("/stream.ts") -> serveMpegTsStream(sock, out, isHead, remote)
                reqLine.contains("/photo.jpg") -> serveJpegPhoto(out, isHead)
                else -> serveIndexPage(out)
            }
        }
    }

    private fun serveHlsPlaylist(out: OutputStream) {
        val cur = hlsSeq
        // Live-start guard: withhold the playlist until a few segments exist, so
        // players join with a buffer instead of at the very live edge.
        if (cur < LIVE_START_SEGMENTS) {
            val header = "HTTP/1.1 503 Service Unavailable\r\n" +
                "Content-Type: application/vnd.apple.mpegurl\r\n" +
                "Content-Length: 0\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Retry-After: 1\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII)); out.flush()
            log(ProbeLevel.INFO, "HLS", "Live-start: only $cur segment(s) ready - playlist withheld, receiver retries")
            return
        }
        val windowSize = 5
        val startSeq = (cur - windowSize + 1).coerceAtLeast(1)
        val playlist = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXT-X-TARGETDURATION:3")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$startSeq")
            for (s in startSeq..cur) {
                appendLine("#EXTINF:2.0,")
                appendLine("segment_$s.ts")
            }
        }
        val bytes = playlist.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
        "Content-Type: application/vnd.apple.mpegurl\r\n" +
        "Content-Length: ${bytes.size}\r\n" +
        "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
        "Pragma: no-cache\r\n" +
        "Expires: 0\r\n" +
        "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served live.m3u8 (startSeq=$startSeq, cur=$cur)")
    }

    private fun serveHlsSegment(reqLine: String, out: OutputStream, isHeadOnly: Boolean) {
        val match = Regex("segment_(\\d+)\\.ts").find(reqLine)
        val num = match?.groupValues?.get(1)?.toIntOrNull() ?: hlsSeq
        // A listed segment can lag a few ms behind the playlist write. Wait for
        // it briefly instead of answering 200 with 0 bytes, which stalls renderers.
        var waited = 0
        var bytes = hlsSegments[num]
        while (bytes == null && waited++ < 30) { Thread.sleep(100); bytes = hlsSegments[num] }
        if (bytes == null) {
            val header = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.US_ASCII)); out.flush()
            log(ProbeLevel.WARN, "HLS", "segment_$num.ts requested but never appeared - 404")
            return
        }
        val header = "HTTP/1.1 200 OK\r\n" +
        "Content-Type: video/mp2t\r\n" +
        "Content-Length: ${bytes.size}\r\n" +
        "Cache-Control: public, max-age=10\r\n" +
        "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly && bytes.isNotEmpty()) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "HLS", "Served segment_$num.ts (${bytes.size}B)")
    }

    private fun serveJpegPhoto(out: OutputStream, isHeadOnly: Boolean) {
        val jpegBytes = generateTestFrameJpeg(++frameSeq)
        val header = "HTTP/1.1 200 OK\r\nServer: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpegBytes.size}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(jpegBytes)
        out.flush()
        log(ProbeLevel.OK, "DLNA_PHOTO", "Served photo.jpg (${jpegBytes.size}B)")
    }

    private fun serveMpegTsStream(sock: Socket, out: OutputStream, isHeadOnly: Boolean, remote: String) {
        val header = "HTTP/1.1 200 OK\r\n" +
        "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
        "Content-Type: video/mp2t\r\n" +
        "TransferMode.dlna.org: Streaming\r\n" +
        "contentFeatures.dlna.org: DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n" +
        "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.flush()
        if (isHeadOnly) return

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
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            inputSurface = codec.createInputSurface()
            codec.start()

            val m = MpegTsMuxer(out).apply { writePatAndPmt() }
            muxer = m
            val bufferInfo = MediaCodec.BufferInfo()
            var localSeq = 0L
            val renderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

            // Absolute wall-clock pacing for BOTH tracks, replacing Thread.sleep(30)
            // (which drifted long by the encode time every frame): video frame N is
            // due at t0 + N*frameDueMs; audio frame K at t0 + K*1024/44.1 ms.
            val t0 = SystemClock.elapsedRealtime()
            val frameDueMs = 1000L / fps
            var frameIndex = 0L
            var audioIndex = 0L

            var streaming = true
            while (running.get() && streaming && !sock.isClosed) {
                val dueAt = t0 + frameIndex * frameDueMs
                val waitMs = dueAt - SystemClock.elapsedRealtime()
                if (waitMs > 0) Thread.sleep(waitMs)
                frameIndex++
                val audioNowMs = SystemClock.elapsedRealtime()
                while (MpegTsMuxer.audioFrameDueMs(t0, audioIndex) <= audioNowMs) {
                    m.writeSilentAudioFrame()
                    audioIndex++
                }
                localSeq++
                val canvas = inputSurface.lockHardwareCanvas()
                drawLiveTestPattern(canvas, width, height, localSeq, renderPaint)
                inputSurface.unlockCanvasAndPost(canvas)

                var drained = false
                while (!drained) {
                    val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                    if (outIndex >= 0) {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val nalData = ByteArray(bufferInfo.size)
                            outBuf.get(nalData)
                            val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (isKey) m.writePatAndPmt()
                            runCatching {
                                m.writeAccessUnit(nalData, isKeyframe = isKey, fps = fps)
                                out.flush()
                            }.onFailure { streaming = false; drained = true }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                    } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) { drained = true }
                }
            }
        } catch (t: Throwable) {
            log(ProbeLevel.WARN, "MPEG_TS", "Stream ended ($remote): ${t.message}")
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { inputSurface?.release() }
            log(ProbeLevel.INFO, "MPEG_TS", "Encoder stopped. Total sent: ${muxer?.totalBytesSent ?: 0}B")
        }
    }

    private fun drawLiveTestPattern(canvas: Canvas, w: Int, h: Int, seq: Long, paint: Paint) {
        canvas.drawColor(Color.parseColor("#090D12"))
        val barColors = intArrayOf(
            Color.parseColor("#18212E"), Color.parseColor("#00E5FF"), Color.parseColor("#10B981"),
            Color.parseColor("#F59E0B"), Color.parseColor("#EF4444"), Color.parseColor("#3B82F6"), Color.parseColor("#233042")
        )
        val barWidth = w.toFloat() / barColors.size
        for (i in barColors.indices) {
            paint.color = barColors[i]
            canvas.drawRect(i * barWidth, 0f, (i + 1) * barWidth, 120f, paint)
        }
        val sweepX = ((seq % 60) / 60f) * w
        paint.color = Color.parseColor("#00E5FF"); paint.strokeWidth = 8f
        canvas.drawLine(sweepX, 120f, sweepX, h.toFloat(), paint)

        paint.typeface = Typeface.MONOSPACE
        paint.color = Color.parseColor("#F1F5F9"); paint.textSize = 46f
        canvas.drawText("ENTROPIC-CAST LIVE HLS", 70f, 240f, paint)
        paint.color = Color.parseColor("#00E5FF"); paint.textSize = 34f
        val timeStr = timeFmt.format(Date())
        canvas.drawText("FRAME #$seq | CLOCK: $timeStr", 70f, 320f, paint)
        paint.color = Color.parseColor("#10B981"); paint.textSize = 28f
        canvas.drawText("1280x720 @ 30 FPS | 2.0s Segments | Monotonic PTS", 70f, 400f, paint)
    }

    private fun generateTestFrameJpeg(seq: Long): ByteArray {
        val w = 1280; val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp); val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        drawLiveTestPattern(canvas, w, h, seq, paint)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun serveIndexPage(out: OutputStream) {
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/live.m3u8'>HLS Playlist</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII)); out.write(bytes); out.flush()
    }

    private fun postSoap(urlStr: String, soapAction: String, xmlBody: String, label: String): Boolean {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500; readTimeout = 3000; doOutput = true; requestMethod = "POST"
                setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
                setRequestProperty("SOAPAction", "\"$soapAction\"")
            }
            conn.outputStream.use { it.write(xmlBody.toByteArray(Charsets.UTF_8)) }
            val ok = conn.responseCode in 200..299
            log(if (ok) ProbeLevel.OK else ProbeLevel.WARN, "SOAP", "$label -> HTTP ${conn.responseCode}")
            conn.disconnect(); ok
        }.getOrElse { err -> log(ProbeLevel.FAIL, "SOAP", "$label error: ${err.message ?: err.javaClass.simpleName}"); false }
    }

    private fun getLocalIpAddress(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
            for (intf in interfaces) {
                if (intf.isLoopback || !intf.isUp) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress
                        if (host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) return@runCatching host
                    }
                }
            }
            ""
        }.getOrDefault("")
    }

    /**
     * The local IPv4 the receiver can actually route back to: prefer an
     * address that shares the target's subnet. On P2P links the phone carries
     * two IPv4s (internet-facing + dongle link) and plain enumeration picks
     * the internet one (field log: URLs pointed at 10.3.26.30 while the dongle
     * lived on 192.168.203.x - it never fetched anything). Interface prefix
     * length is used when sane; P2P /32 and unknown (-1) fall back to /24.
     */
    internal fun getLocalIpAddressForTarget(targetHost: String): String {
        return runCatching {
            val target = java.net.InetAddress.getByName(targetHost).address
            if (target.size != 4) return@runCatching getLocalIpAddress()
            var fallback: String? = null
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
            for (intf in interfaces) {
                if (intf.isLoopback || !intf.isUp) continue
                for (ia in intf.interfaceAddresses) {
                    val a = ia.address ?: continue
                    if (a !is java.net.Inet4Address || a.isLoopbackAddress) continue
                    val host = a.hostAddress ?: continue
                    if (!host.startsWith("192.168.") && !host.startsWith("10.") && !host.startsWith("172.")) continue
                    if (fallback == null) fallback = host
                    val rawPrefix = ia.networkPrefixLength.toInt()
                    val prefix = if (rawPrefix in 1..30) rawPrefix else 24
                    if (sameSubnet(a.address, target, prefix)) return@runCatching host
                }
            }
            fallback ?: ""
        }.getOrDefault("")
    }

    /** True when two 4-byte addresses share the first [prefix] bits. */
    internal fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefix !in 1..32) return false
        val full = prefix / 8
        for (i in 0 until full) if (a[i] != b[i]) return false
        val rem = prefix % 8
        if (rem > 0) {
            val mask = (-1 shl (8 - rem)) and 0xFF
            if ((a[full].toInt() and mask) != (b[full].toInt() and mask)) return false
        }
        return true
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        /**
         * Segments that must exist before the live playlist is advertised to a
         * receiver. WS6: with 3 (6 s) the Andowl joined at the live edge with no
         * cushion and rebuffered mid-run; 6 (12 s) puts its join point a full
         * window behind the edge. The pre-cast wait below must cover 6 x 2 s.
         */
        private const val LIVE_START_SEGMENTS = 6

        /** 100 ms steps the pre-cast wait may take while segments build up (30 s ceiling). */
        private const val WAIT_STEPS_BUDGET = 300

        /** AVTransport:1 Stop envelope (InstanceID 0) - same shape the audit's soap() sends. */
        private const val STOP_SOAP = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Stop></s:Body></s:Envelope>"""
    }
}
