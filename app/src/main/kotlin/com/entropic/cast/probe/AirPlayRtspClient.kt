package com.entropic.cast.probe

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Real AirPlay RTSP Mirroring Handshake Engine (Port 7100 / 7000).
 *
 * Targeted at AirPlay 1/2 mirroring receivers (AppleTV3,2 / EZAir1,1 / Actions Micro):
 *  - Port 7100: Dedicated AirPlay Screen Mirroring port.
 *  - Sequence:
 *     1. GET /stream.xml on port 7100 (returns 720p geometry & refresh rate).
 *     2. SETUP on port 7100 with AirPlay Transport headers (specifying UDP video & timing ports).
 *     3. RECORD on port 7100 to start the hardware video plane.
 */
class AirPlayRtspClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {

    data class RtspSessionInfo(
        val success: Boolean,
        val serverUdpPort: Int = 42030,
        val sessionId: String = "",
        val summary: String = ""
    )

    fun executeRtspHandshake(targetHost: String, port: Int = 7100): RtspSessionInfo {
        val host = targetHost.trim()
        if (host.isEmpty()) {
            log(ProbeLevel.FAIL, "RTSP", "Target IP is empty")
            return RtspSessionInfo(false, summary = "Empty target IP")
        }

        log(ProbeLevel.STEP, "RTSP", "Initiating AirPlay Mirroring Handshake to $host:$port ...")

        // Try Port 7100 first (AirPlay Mirroring), fallback to Port 7000
        val portsToTry = listOf(port, if (port == 7100) 7000 else 7100)
        for (p in portsToTry) {
            val res = tryPortHandshake(host, p)
            if (res.success) return res
        }

        return RtspSessionInfo(false, summary = "RTSP Handshake failed on ports 7100 & 7000")
    }

    private fun tryPortHandshake(host: String, port: Int): RtspSessionInfo {
        log(ProbeLevel.STEP, "RTSP", "Trying AirPlay Mirroring on $host:$port ...")
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 2500)
                sock.soTimeout = 3000
                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
                val inReader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

                var cseq = 1

                // --- STEP 1: GET /stream.xml ---
                val reqStreamXml = "GET /stream.xml HTTP/1.1\r\n" +
                        "Host: $host:$port\r\n" +
                        "User-Agent: AirPlay/220.68\r\n" +
                        "Connection: keep-alive\r\n\r\n"
                out.write(reqStreamXml)
                out.flush()

                val respStreamXml = readRtspResponse(inReader)
                log(if (respStreamXml.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_XML", "GET /stream.xml ($port) -> ${respStreamXml.statusLine}")
                if (!respStreamXml.isOk) {
                    return RtspSessionInfo(false, summary = "GET /stream.xml failed on $port")
                }

                // --- STEP 2: SETUP ---
                val reqSetup = "SETUP rtsp://$host/stream RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "Transport: RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=42030;timing_port=42031\r\n" +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqSetup)
                out.flush()

                val respSetup = readRtspResponse(inReader)
                log(if (respSetup.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_SET", "SETUP ($port) -> ${respSetup.statusLine}")

                val negotiatedPort = parseServerPort(respSetup.rawHeaders) ?: 42030
                val sessionId = respSetup.headers["session"].orEmpty()

                // --- STEP 3: RECORD ---
                val reqRecord = "RECORD rtsp://$host/stream RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "Range: ntp=0.000000-\r\n" +
                        (if (sessionId.isNotEmpty()) "Session: $sessionId\r\n" else "") +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqRecord)
                out.flush()

                val respRecord = readRtspResponse(inReader)
                log(if (respRecord.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_REC", "RECORD ($port) -> ${respRecord.statusLine}")

                val summary = "AirPlay Mirroring Active on Port $port | Assigned UDP Port=$negotiatedPort"
                log(ProbeLevel.OK, "RTSP_DONE", summary)
                return RtspSessionInfo(true, serverUdpPort = negotiatedPort, sessionId = sessionId, summary = summary)
            }
        } catch (t: Throwable) {
            log(ProbeLevel.WARN, "RTSP", "Port $port error: ${t.message}")
            return RtspSessionInfo(false, summary = "Port $port error: ${t.message}")
        }
    }

    private data class RtspResponse(
        val statusLine: String,
        val isOk: Boolean,
        val headers: Map<String, String>,
        val rawHeaders: String
    )

    private fun readRtspResponse(reader: BufferedReader): RtspResponse {
        val statusLine = reader.readLine()?.trim().orEmpty()
        val headers = HashMap<String, String>()
        val sb = StringBuilder()
        sb.appendLine(statusLine)

        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) break
            sb.appendLine(line)
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }

        val isOk = statusLine.contains("200") || statusLine.contains("OK")
        return RtspResponse(statusLine, isOk, headers, sb.toString().trim())
    }

    private fun parseServerPort(headers: String): Int? {
        val match = Regex("server_port=(\\d+)", RegexOption.IGNORE_CASE).find(headers)
        return match?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
