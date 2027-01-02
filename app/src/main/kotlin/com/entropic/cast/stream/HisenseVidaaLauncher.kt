package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin MQTT 3.1.1 launcher for Hisense VIDAA Smart TVs (2016–2026, TCP port 36669).
 *
 * Implements the documented Hisense VIDAA local Mosquitto broker protocol:
 *  - Connects to `host:36669` over TLS (VIDAA U4–U8) with automatic plain-TCP fallback (VIDAA U2.5–U3).
 *  - Authenticates with standard local RemoteNow credentials (`hisenseservice` / `multimqttservice`).
 *  - Publishes Browser URL launch to `/remoteapp/tv/ui_service/<clientId>/actions/launchapp`
 *    pointing straight to EntropicDirect (`http://<phoneIp>:8088/direct`) for zero-lag mirroring.
 *  - Sends `KEY_EXIT` to `/remoteapp/tv/remote_service/<clientId>/actions/sendkey` on Stop.
 */
object HisenseVidaaLauncher {
    const val MQTT_PORT: Int = 36669
    const val DEFAULT_USER: String = "hisenseservice"
    const val DEFAULT_PASS: String = "multimqttservice"

    data class VidaaResult(
        val ok: Boolean,
        val detail: String,
        val usedTls: Boolean = false
    )

    /** Builds a compliant MQTT 3.1.1 CONNECT packet (QoS 0, Clean Session, Username + Password). */
    fun buildMqttConnectPacket(
        clientId: String,
        username: String = DEFAULT_USER,
        password: String = DEFAULT_PASS,
        keepAliveSec: Int = 30
    ): ByteArray {
        val varAndPayload = ByteArrayOutputStream(128)
        // Protocol Name "MQTT", Level 4 (3.1.1)
        writeMqttString(varAndPayload, "MQTT")
        varAndPayload.write(0x04)
        // Connect flags: CleanSession(0x02) | Username(0x80) | Password(0x40)
        varAndPayload.write(0xC2)
        // Keep alive (BE uint16)
        varAndPayload.write((keepAliveSec ushr 8) and 0xFF)
        varAndPayload.write(keepAliveSec and 0xFF)
        writeMqttString(varAndPayload, clientId)
        writeMqttString(varAndPayload, username)
        writeMqttString(varAndPayload, password)
        return frameMqttPacket(0x10, varAndPayload.toByteArray())
    }

    /** Builds a compliant MQTT 3.1.1 QoS-0 PUBLISH packet. */
    fun buildMqttPublishPacket(topic: String, payload: String): ByteArray {
        val body = ByteArrayOutputStream(topic.length + payload.length + 4)
        writeMqttString(body, topic)
        body.write(payload.toByteArray(Charsets.UTF_8))
        return frameMqttPacket(0x30, body.toByteArray())
    }

    /** Builds a compliant MQTT 3.1.1 DISCONNECT packet. */
    fun buildMqttDisconnectPacket(): ByteArray = byteArrayOf(0xE0.toByte(), 0x00)

    /** Builds the VIDAA Browser launch JSON payload targeting [castUrl]. */
    fun buildLaunchBrowserJson(castUrl: String): String {
        val escaped = castUrl
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
            .replace("\t", "\\t")
        return """{"name":"Browser","urlType":37,"storeType":0,"url":"$escaped"}"""
    }

    fun launchBrowser(
        host: String,
        castUrl: String,
        port: Int = MQTT_PORT,
        onLog: (ProbeLogEntry) -> Unit
    ): VidaaResult {
        val connId = SessionTimeline.nextConnId()
        val clientId = "EntropicCast-${java.util.UUID.randomUUID().toString().take(8)}"
        val topic = "/remoteapp/tv/ui_service/$clientId/actions/launchapp"
        val payload = buildLaunchBrowserJson(castUrl)

        // Try TLS first (VIDAA U4-U8), then plain TCP (VIDAA U2.5-U3)
        for (useTls in booleanArrayOf(true, false)) {
            val res = publishOnce(host, port, useTls, clientId, topic, payload, connId)
            if (res.ok) {
                SessionTimeline.tx("VIDAA_MQTT", "Launched Browser -> $castUrl (tls=$useTls)", connId)
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "VIDAA", "Launched Hisense VIDAA Browser -> $castUrl (${if (useTls) "TLS" else "TCP"})"))
                return res
            }
        }
        val msg = "Hisense VIDAA MQTT :$port did not accept Browser launch (TV may require pairing PIN or use DLNA/Universal Browser)"
        SessionTimeline.err("VIDAA_MQTT", msg, connId = connId)
        onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "VIDAA", msg))
        return VidaaResult(false, msg)
    }

    fun closeBrowser(host: String, port: Int = MQTT_PORT, onLog: (ProbeLogEntry) -> Unit) {
        val connId = SessionTimeline.nextConnId()
        val clientId = "EntropicCast-${java.util.UUID.randomUUID().toString().take(8)}"
        val topic = "/remoteapp/tv/remote_service/$clientId/actions/sendkey"
        for (useTls in booleanArrayOf(true, false)) {
            if (publishOnce(host, port, useTls, clientId, topic, "KEY_EXIT", connId).ok) {
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "VIDAA", "Sent KEY_EXIT to Hisense VIDAA TV"))
                return
            }
        }
    }

    private fun publishOnce(
        host: String,
        port: Int,
        useTls: Boolean,
        clientId: String,
        topic: String,
        payload: String,
        connId: Int
    ): VidaaResult {
        var sock: Socket? = null
        return try {
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), 3_500)
            raw.soTimeout = 3_500
            raw.tcpNoDelay = true
            sock = if (useTls) {
                val ctx = SSLContext.getInstance("TLS")
                ctx.init(null, arrayOf<TrustManager>(TrustAllVidaaCert), SecureRandom())
                val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
                try {
                    ssl.startHandshake()
                    ssl
                } catch (t: Throwable) {
                    // R6: a failed TLS handshake must still close the wrapped RAW socket —
                    // `sock` is still null here (the assignment never completed), so the
                    // finally below only saw the SSLSocket-less leak; VIDAA U2.5-U3 TVs
                    // speak plain MQTT and fail the TLS attempt on EVERY launch, so this
                    // leaked one fd per cast on exactly the TVs the plain fallback serves.
                    runCatching { ssl.close() }
                    runCatching { raw.close() }
                    throw t
                }
            } else {
                raw
            }
            val out = BufferedOutputStream(sock.getOutputStream(), 4096)
            val input = BufferedInputStream(sock.getInputStream(), 4096)
            out.write(buildMqttConnectPacket(clientId))
            out.flush()

            // Expect MQTT CONNACK: [0x20, 0x02, flags, returnCode]
            val connack = readExact(input, 4)
            if (connack == null || (connack[0].toInt() and 0xF0) != 0x20 || (connack[1].toInt() and 0xFF) != 0x02) {
                return VidaaResult(false, "No MQTT CONNACK (tls=$useTls)", useTls)
            }
            val rc = connack[3].toInt() and 0xFF
            if (rc != 0) {
                return VidaaResult(false, "MQTT CONNACK refused rc=$rc (tls=$useTls)", useTls)
            }
            out.write(buildMqttPublishPacket(topic, payload))
            out.write(buildMqttDisconnectPacket())
            out.flush()
            runCatching { Thread.sleep(80L) }
            VidaaResult(true, "Hisense VIDAA MQTT published to $topic (tls=$useTls)", useTls)
        } catch (t: Throwable) {
            SessionTimeline.state("VIDAA_MQTT", "Attempt tls=$useTls failed: ${t.javaClass.simpleName}: ${t.message}", connId)
            VidaaResult(false, t.message ?: "MQTT connect error", useTls)
        } finally {
            runCatching { sock?.close() }
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) return null
            off += n
        }
        return buf
    }

    private fun writeMqttString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.write((bytes.size ushr 8) and 0xFF)
        out.write(bytes.size and 0xFF)
        out.write(bytes)
    }

    private fun frameMqttPacket(fixedHeader: Int, remaining: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(remaining.size + 5)
        out.write(fixedHeader)
        var len = remaining.size
        do {
            var digit = len and 0x7F
            len = len ushr 7
            if (len > 0) digit = digit or 0x80
            out.write(digit)
        } while (len > 0)
        out.write(remaining)
        return out.toByteArray()
    }

    private object TrustAllVidaaCert : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
