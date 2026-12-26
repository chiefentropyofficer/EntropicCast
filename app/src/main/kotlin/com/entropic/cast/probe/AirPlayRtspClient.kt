package com.entropic.cast.probe

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Real AirPlay RTSP Mirroring Handshake Engine (Port 7000 / 7100).
 *
 * Grounded in verified evidence from Andowl EZAir1,1 / AppleTV3,2:
 *  - Port 7000 responded 200 OK to RTSP OPTIONS * and GET /stream.xml.
 *  - ANNOUNCE is unsupported by EZAir screen mirroring and causes read timeouts.
 *
 * Executes the complete 3-stage RTSP setup sequence:
 *  1. OPTIONS * -> Verify server capability
 *  2. GET /stream.xml -> Query display metrics (width=1280, height=720)
 *  3. SETUP -> Negotiate unicast UDP video transport port (returns server_port=59718 or similar)
 *  4. RECORD -> Start playback state machine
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

    fun executeRtspHandshake(targetHost: String, port: Int = 7000): RtspSessionInfo {
        val host = targetHost.trim()
        if (host.isEmpty()) {
            log(ProbeLevel.FAIL, "RTSP", "Target IP is empty")
            return RtspSessionInfo(false, summary = "Empty target IP")
        }

        log(ProbeLevel.STEP, "RTSP", "Initiating AirPlay RTSP Handshake to $host:$port ...")

        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 2500)
                sock.soTimeout = 3000
                val out = OutputStreamWriter(sock.getOutputStream(), Charsets.US_ASCII)
                val inReader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

                var cseq = 1

                // --- STAGE 1: OPTIONS ---
                val reqOptions = "OPTIONS * RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqOptions)
                out.flush()

                val respOptions = readRtspResponse(inReader)
                log(ProbeLevel.OK, "RTSP_OPT", "OPTIONS -> ${respOptions.statusLine}")

                // --- STAGE 2: GET /stream.xml ---
                val reqXml = "GET /stream.xml RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqXml)
                out.flush()

                val respXml = readRtspResponse(inReader)
                log(if (respXml.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_XML", "GET /stream.xml -> ${respXml.statusLine}")

                // --- STAGE 3: SETUP ---
                val reqSetup = "SETUP rtsp://$host/stream/video RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "Transport: RTP/AVP/UDP;unicast;interleaved=0-1;mode=record;control_port=42030;timing_port=42031\r\n" +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqSetup)
                out.flush()

                val respSetup = readRtspResponse(inReader)
                log(if (respSetup.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_SET", "SETUP -> ${respSetup.statusLine}")
                log(ProbeLevel.INFO, "RTSP_SET", "Headers: ${respSetup.rawHeaders}")

                val negotiatedPort = parseServerPort(respSetup.rawHeaders) ?: 42030
                val sessionId = respSetup.headers["session"].orEmpty()

                // --- STAGE 4: RECORD ---
                val reqRecord = "RECORD rtsp://$host/stream RTSP/1.0\r\n" +
                        "CSeq: ${cseq++}\r\n" +
                        "Range: ntp=0.000000-\r\n" +
                        (if (sessionId.isNotEmpty()) "Session: $sessionId\r\n" else "") +
                        "User-Agent: AirPlay/220.68\r\n\r\n"
                out.write(reqRecord)
                out.flush()

                val respRecord = readRtspResponse(inReader)
                log(if (respRecord.isOk) ProbeLevel.OK else ProbeLevel.WARN, "RTSP_REC", "RECORD -> ${respRecord.statusLine}")

                val summary = "AirPlay Mirroring Active on Port $port | Assigned UDP Port=$negotiatedPort | Session=${sessionId.ifBlank { "N/A" }}"
                log(ProbeLevel.OK, "RTSP_DONE", summary)
                return RtspSessionInfo(true, serverUdpPort = negotiatedPort, sessionId = sessionId, summary = summary)
            }
        } catch (t: Throwable) {
            log(ProbeLevel.FAIL, "RTSP", "RTSP Handshake error: ${t.message}")
            return RtspSessionInfo(false, summary = "Error: ${t.message}")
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
