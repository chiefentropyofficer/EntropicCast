package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/**
 * Pure-Kotlin Google Cast v2 (`:8009`) Protobuf wire codec & JSON message builders.
 * Zero third-party or Android dependencies so every wire byte is unit-testable on the plain JVM.
 *
 * Implements Chromium `extensions/common/api/cast_channel/cast_channel.proto`:
 *   message CastMessage {
 *     required ProtocolVersion protocol_version = 1; // 0 = CASTV2_1_0
 *     required string source_id = 2;
 *     required string destination_id = 3;
 *     required string namespace = 4;
 *     required PayloadType payload_type = 5;         // 0 = STRING, 1 = BINARY
 *     optional string payload_utf8 = 6;
 *     optional bytes payload_binary = 7;
 *   }
 * Framed on the TLS stream with a 4-byte big-endian unsigned length prefix.
 */
object CastV2Protocol {
    const val PORT: Int = 8009
    const val PROTOCOL_VERSION_CASTV2_1_0: Int = 0
    const val PAYLOAD_STRING: Int = 0
    const val PAYLOAD_BINARY: Int = 1

    const val RECEIVER_DEFAULT_ID: String = "receiver-0"
    const val NS_CONNECTION: String = "urn:x-cast:com.google.cast.tp.connection"
    const val NS_HEARTBEAT: String = "urn:x-cast:com.google.cast.tp.heartbeat"
    const val NS_RECEIVER: String = "urn:x-cast:com.google.cast.receiver"
    const val NS_MEDIA: String = "urn:x-cast:com.google.cast.media"
    const val NS_WEBRTC: String = "urn:x-cast:com.google.cast.webrtc"
    const val NS_AUTH: String = "urn:x-cast:com.google.cast.tp.deviceauth"
    const val NS_DASHCAST_MADMOD: String = "urn:x-cast:com.madmod.dashcast"
    const val NS_DASHCAST_OFFD: String = "urn:x-cast:es.offd.dashcast"

    const val APP_CHROME_MIRRORING: String = "0F5096E8"
    const val APP_DEFAULT_MEDIA_RECEIVER: String = "CC1AD845"
    const val APP_DASHCAST: String = "84912283"

    // Cast v2 caps a single framed message at 64 KiB (65536 bytes) per the Cast platform spec.
    private const val MAX_PACKET_BYTES: Int = 65_536

    data class CastMessage(
        val protocolVersion: Int = PROTOCOL_VERSION_CASTV2_1_0,
        val sourceId: String,
        val destinationId: String,
        val namespace: String,
        val payloadType: Int = PAYLOAD_STRING,
        val payloadUtf8: String? = null,
        val payloadBinary: ByteArray? = null
    )

    /** Serializes a [CastMessage] to raw Protobuf2 bytes (explicitly writing required 0-valued varints). */
    fun encodeProtobuf(msg: CastMessage): ByteArray {
        val out = ByteArrayOutputStream(128)
        // Field 1: required varint protocol_version
        writeTag(out, 1, 0)
        writeVarint(out, msg.protocolVersion.toLong())
        // Field 2: required string source_id
        writeLengthDelimited(out, 2, msg.sourceId.toByteArray(Charsets.UTF_8))
        // Field 3: required string destination_id
        writeLengthDelimited(out, 3, msg.destinationId.toByteArray(Charsets.UTF_8))
        // Field 4: required string namespace
        writeLengthDelimited(out, 4, msg.namespace.toByteArray(Charsets.UTF_8))
        // Field 5: required varint payload_type
        writeTag(out, 5, 0)
        writeVarint(out, msg.payloadType.toLong())
        // Field 6 or 7: optional payload
        if (msg.payloadType == PAYLOAD_STRING && msg.payloadUtf8 != null) {
            writeLengthDelimited(out, 6, msg.payloadUtf8.toByteArray(Charsets.UTF_8))
        } else if (msg.payloadType == PAYLOAD_BINARY && msg.payloadBinary != null) {
            writeLengthDelimited(out, 7, msg.payloadBinary)
        }
        return out.toByteArray()
    }

    /** Wraps raw Protobuf bytes with the 4-byte big-endian Cast v2 length prefix. */
    fun encodeFramed(msg: CastMessage): ByteArray {
        val body = encodeProtobuf(msg)
        val framed = ByteArray(4 + body.size)
        framed[0] = ((body.size ushr 24) and 0xFF).toByte()
        framed[1] = ((body.size ushr 16) and 0xFF).toByte()
        framed[2] = ((body.size ushr 8) and 0xFF).toByte()
        framed[3] = (body.size and 0xFF).toByte()
        System.arraycopy(body, 0, framed, 4, body.size)
        return framed
    }

    fun writeFramed(out: OutputStream, msg: CastMessage) {
        out.write(encodeFramed(msg))
        out.flush()
    }

    /**
     * Thrown by [readFramed] when the socket read times out AFTER bytes of the current frame
     * were already consumed: the stream position is now mid-frame, so framing is
     * desynchronized — callers must treat this as fatal staleness (B-11), never as a
     * benign idle retry. A timeout with zero consumed bytes stays a plain
     * [SocketTimeoutException] and remains retryable.
     */
    class MidFrameTimeoutException(cause: SocketTimeoutException) : IOException(cause)

    /** Reads one 4-byte-prefixed CastMessage from [input], returning null on clean EOF. */
    fun readFramed(input: InputStream): CastMessage? {
        val hdr = ByteArray(4)
        var got = 0
        try {
            while (got < 4) {
                val n = input.read(hdr, got, 4 - got)
                if (n < 0) {
                    if (got == 0) return null
                    throw EOFException("Truncated CastMessage length header ($got/4)")
                }
                got += n
            }
        } catch (e: SocketTimeoutException) {
            // B-11: got > 0 means part of the length header is already consumed — the next
            // readFramed would misparse the tail. Only a fully-idle timeout (got == 0) is
            // safe to retry.
            if (got > 0) throw MidFrameTimeoutException(e)
            throw e
        }
        val len = ((hdr[0].toInt() and 0xFF) shl 24) or
            ((hdr[1].toInt() and 0xFF) shl 16) or
            ((hdr[2].toInt() and 0xFF) shl 8) or
            (hdr[3].toInt() and 0xFF)
        if (len <= 0 || len > MAX_PACKET_BYTES) {
            throw IllegalStateException("Invalid CastMessage frame length: $len")
        }
        val body = ByteArray(len)
        var off = 0
        try {
            while (off < len) {
                val n = input.read(body, off, len - off)
                if (n < 0) throw EOFException("Truncated CastMessage body ($off/$len)")
                off += n
            }
        } catch (e: SocketTimeoutException) {
            // B-11: the 4-byte length header is already consumed — any timeout here leaves
            // the stream mid-frame. Fatal, never retry.
            throw MidFrameTimeoutException(e)
        }
        return decodeProtobuf(body)
    }

    fun decodeProtobuf(bytes: ByteArray): CastMessage {
        var pos = 0
        var protoVer = 0
        var srcId = ""
        var dstId = ""
        var ns = ""
        var payloadType = PAYLOAD_STRING
        var payloadUtf8: String? = null
        var payloadBin: ByteArray? = null

        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (pos < bytes.size && shift < 64) {
                val b = bytes[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res
                shift += 7
            }
            return res
        }

        while (pos < bytes.size) {
            val tag = readVarint().toInt()
            val fieldNum = tag ushr 3
            val wireType = tag and 0x07
            when (wireType) {
                0 -> {
                    val v = readVarint().toInt()
                    when (fieldNum) {
                        1 -> protoVer = v
                        5 -> payloadType = v
                    }
                }
                2 -> {
                    // Clamp to the remaining bytes so a corrupt/huge length varint (e.g. 0x7FFFFFFF)
                    // can never overflow pos+len negative or throw (L-1).
                    val len = readVarint().coerceIn(0L, (bytes.size - pos).toLong()).toInt()
                    val end = pos + len
                    val slice = bytes.copyOfRange(pos, end)
                    pos = end
                    when (fieldNum) {
                        2 -> srcId = String(slice, Charsets.UTF_8)
                        3 -> dstId = String(slice, Charsets.UTF_8)
                        4 -> ns = String(slice, Charsets.UTF_8)
                        6 -> payloadUtf8 = String(slice, Charsets.UTF_8)
                        7 -> payloadBin = slice
                    }
                }
                1 -> pos = (pos + 8).coerceAtMost(bytes.size)
                5 -> pos = (pos + 4).coerceAtMost(bytes.size)
                else -> break
            }
        }
        return CastMessage(
            protocolVersion = protoVer,
            sourceId = srcId,
            destinationId = dstId,
            namespace = ns,
            payloadType = payloadType,
            payloadUtf8 = payloadUtf8,
            payloadBinary = payloadBin
        )
    }

    const val PLATFORM_SENDER_ID: String = "sender-0"
    const val SIG_ALG_RSASSA_PKCS1V15: Long = 1L
    const val HASH_ALG_SHA1: Long = 0L
    const val HASH_ALG_SHA256: Long = 1L

    data class DeviceAuthReply(
        val hasResponse: Boolean = false,
        val hasError: Boolean = false,
        val errorType: Int = -1
    )

    /**
     * Builds a Cast v2 `DeviceAuthMessage { challenge: AuthChallenge { signature_algorithm: RSASSA_PKCS1v15(1), sender_nonce, hash_algorithm: SHA256(1) } }`
     * payload (binary protobuf2) per Chromium `components/cast_channel/proto/cast_channel.proto`.
     */
    fun buildDeviceAuthChallengePayload(nonce: ByteArray): ByteArray =
        buildDeviceAuthChallengePayload(nonce, HASH_ALG_SHA256)

    /**
     * Same challenge with an explicit [hashAlgorithm]: `HASH_ALG_SHA1` (0) is offered on retry to
     * legacy receivers that answer the default SHA256 challenge with an AuthError (M-14).
     */
    fun buildDeviceAuthChallengePayload(nonce: ByteArray, hashAlgorithm: Long): ByteArray {
        val challenge = ByteArrayOutputStream(32)
        // field 1: signature_algorithm = 1 (RSASSA_PKCS1v15)
        writeTag(challenge, 1, 0)
        writeVarint(challenge, SIG_ALG_RSASSA_PKCS1V15)
        // field 2: sender_nonce (16 random bytes)
        writeLengthDelimited(challenge, 2, nonce)
        // field 3: hash_algorithm (SHA1=0, SHA256=1 in cast_channel.proto)
        writeTag(challenge, 3, 0)
        writeVarint(challenge, hashAlgorithm)

        val outer = ByteArrayOutputStream(40)
        // DeviceAuthMessage.challenge = field 1 (length-delimited)
        writeLengthDelimited(outer, 1, challenge.toByteArray())
        return outer.toByteArray()
    }

    /** Parses a binary `DeviceAuthMessage` reply (`response` field 2 vs `error` field 3). */
    fun parseDeviceAuthReply(bytes: ByteArray?): DeviceAuthReply {
        if (bytes == null || bytes.isEmpty()) return DeviceAuthReply()
        var pos = 0
        var hasResp = false
        var hasErr = false
        var errType = -1

        fun readVarint(buf: ByteArray, pStart: Int): Pair<Long, Int> {
            var p = pStart
            var res = 0L
            var shift = 0
            while (p < buf.size && shift < 64) {
                val b = buf[p++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res to p
                shift += 7
            }
            return res to p
        }

        while (pos < bytes.size) {
            val (tag, nextPos) = readVarint(bytes, pos)
            pos = nextPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val (_, np) = readVarint(bytes, pos)
                    pos = np
                }
                2 -> {
                    val (lenL, np) = readVarint(bytes, pos)
                    pos = np
                    // Same overflow-safe clamp as decodeProtobuf: one corrupt field must never throw (L-1).
                    val len = lenL.coerceIn(0L, (bytes.size - pos).toLong()).toInt()
                    val end = pos + len
                    val slice = bytes.copyOfRange(pos, end)
                    pos = end
                    when (fieldNum) {
                        2 -> hasResp = slice.isNotEmpty()
                        3 -> {
                            hasErr = true
                            // AuthError { required ErrorType error_type = 1; }
                            var ep = 0
                            while (ep < slice.size) {
                                val (et, enp) = readVarint(slice, ep)
                                ep = enp
                                if ((et ushr 3).toInt() == 1 && (et and 0x07L).toInt() == 0) {
                                    val (ev, evp) = readVarint(slice, ep)
                                    errType = ev.toInt()
                                    ep = evp
                                } else break
                            }
                        }
                    }
                }
                1 -> pos = (pos + 8).coerceAtMost(bytes.size)
                5 -> pos = (pos + 4).coerceAtMost(bytes.size)
                else -> break
            }
        }
        return DeviceAuthReply(hasResponse = hasResp, hasError = hasErr, errorType = errType)
    }

    /** Structured `AuthResponse` fields needed for sender-side challenge-reply verification (M-14). */
    data class DeviceAuthResponseDetails(
        val signature: ByteArray = ByteArray(0),
        val clientAuthCertificate: ByteArray = ByteArray(0),
        val senderNonce: ByteArray = ByteArray(0),
        /** Wire-declared `hash_algorithm`; null when the field is absent (proto2 default = SHA1). */
        val hashAlgorithm: Long? = null
    )

    /**
     * Parses the `AuthResponse` (DeviceAuthMessage field 2) out of a binary DeviceAuth reply,
     * extracting the fields Chromium `cast_auth_util.cc` verifies against per
     * `cast_channel.proto`: `signature` (1), `client_auth_certificate` (2), `sender_nonce` (5),
     * `hash_algorithm` (6, varint). Returns null when the reply carries no response payload.
     */
    fun parseDeviceAuthResponseDetails(bytes: ByteArray?): DeviceAuthResponseDetails? {
        if (bytes == null || bytes.isEmpty()) return null

        fun readVarint(buf: ByteArray, pStart: Int): Pair<Long, Int> {
            var p = pStart
            var res = 0L
            var shift = 0
            while (p < buf.size && shift < 64) {
                val b = buf[p++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return res to p
                shift += 7
            }
            return res to p
        }

        // Locate the DeviceAuthMessage.response sub-message (field 2, length-delimited).
        var pos = 0
        var response: ByteArray? = null
        while (pos < bytes.size) {
            val (tag, tagPos) = readVarint(bytes, pos)
            pos = tagPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val (_, np) = readVarint(bytes, pos)
                    pos = np
                }
                2 -> {
                    val (lenL, np) = readVarint(bytes, pos)
                    pos = np
                    val len = lenL.coerceIn(0L, (bytes.size - pos).toLong()).toInt()
                    val end = pos + len
                    if (fieldNum == 2) response = bytes.copyOfRange(pos, end)
                    pos = end
                }
                1 -> pos = (pos + 8).coerceAtMost(bytes.size)
                5 -> pos = (pos + 4).coerceAtMost(bytes.size)
                else -> break
            }
        }
        val resp = response ?: return null

        var signature = ByteArray(0)
        var clientCert = ByteArray(0)
        var senderNonce = ByteArray(0)
        var hashAlg: Long? = null
        pos = 0
        while (pos < resp.size) {
            val (tag, tagPos) = readVarint(resp, pos)
            pos = tagPos
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            when (wireType) {
                0 -> {
                    val (v, np) = readVarint(resp, pos)
                    pos = np
                    if (fieldNum == 6) hashAlg = v
                }
                2 -> {
                    val (lenL, np) = readVarint(resp, pos)
                    pos = np
                    val len = lenL.coerceIn(0L, (resp.size - pos).toLong()).toInt()
                    val end = pos + len
                    when (fieldNum) {
                        1 -> signature = resp.copyOfRange(pos, end)
                        2 -> clientCert = resp.copyOfRange(pos, end)
                        5 -> senderNonce = resp.copyOfRange(pos, end)
                    }
                    pos = end
                }
                1 -> pos = (pos + 8).coerceAtMost(resp.size)
                5 -> pos = (pos + 4).coerceAtMost(resp.size)
                else -> break
            }
        }
        return DeviceAuthResponseDetails(
            signature = signature,
            clientAuthCertificate = clientCert,
            senderNonce = senderNonce,
            hashAlgorithm = hashAlg
        )
    }

    // --- JSON Builders (zero android.org.json dependency in wire builders) ---

    fun connectJson(): String = """{"type":"CONNECT","origin":{}}"""
    fun closeJson(): String = """{"type":"CLOSE"}"""
    fun pingJson(): String = """{"type":"PING"}"""
    fun pongJson(): String = """{"type":"PONG"}"""
    fun getStatusJson(requestId: Int): String = """{"type":"GET_STATUS","requestId":$requestId}"""
    fun getAppAvailabilityJson(requestId: Int, appIds: List<String>): String {
        val arr = appIds.joinToString(",") { "\"${escapeJson(it)}\"" }
        return """{"type":"GET_APP_AVAILABILITY","requestId":$requestId,"appId":[$arr]}"""
    }
    fun launchJson(requestId: Int, appId: String): String =
        """{"type":"LAUNCH","requestId":$requestId,"appId":"${escapeJson(appId)}"}"""
    fun stopAppJson(requestId: Int, sessionId: String): String =
        """{"type":"STOP","requestId":$requestId,"sessionId":"${escapeJson(sessionId)}"}"""

    /**
     * Builds an OpenScreen Cast Streaming `OFFER` message on `urn:x-cast:com.google.cast.webrtc`
     * for Chrome Mirroring (`0F5096E8`), negotiating hardware-decoded H.264 Annex-B over AES-128-CTR Cast RTP.
     */
    fun castStreamingOfferJson(
        seqNum: Int,
        videoSsrc: Int,
        width: Int,
        height: Int,
        fps: Int,
        maxBitrateBps: Int,
        targetDelayMs: Int,
        aesKeyHex: String,
        aesIvMaskHex: String,
        includeSilentOpusAudio: Boolean = false,
        audioSsrc: Int = 10001
    ): String {
        val streams = ArrayList<String>(2)
        var idx = 0
        val keyUp = aesKeyHex.uppercase(java.util.Locale.ROOT)
        val ivUp = aesIvMaskHex.uppercase(java.util.Locale.ROOT)
        if (includeSilentOpusAudio) {
            streams += """{"index":${idx++},"type":"audio_source","codecName":"opus","rtpProfile":"cast","rtpPayloadType":127,"ssrc":$audioSsrc,"bitRate":64000,"sampleRate":48000,"timeBase":"1/48000","channels":2,"storeTime":$targetDelayMs,"targetDelay":$targetDelayMs,"aesKey":"$keyUp","aesIvMask":"$ivUp","receiverRtcpEventLog":false}"""
        }
        streams += """{"index":$idx,"type":"video_source","codecName":"h264","rtpProfile":"cast","rtpPayloadType":96,"ssrc":$videoSsrc,"maxBitRate":$maxBitrateBps,"maxFrameRate":"${fps * 1000}/1000","renderMode":"video","resolutions":[{"width":$width,"height":$height}],"timeBase":"1/90000","storeTime":$targetDelayMs,"targetDelay":$targetDelayMs,"rtpExtensions":["adaptive_playout_delay"],"aesKey":"$keyUp","aesIvMask":"$ivUp","receiverRtcpEventLog":false}"""
        return """{"type":"OFFER","seqNum":$seqNum,"offer":{"castMode":"mirroring","receiverGetStatus":true,"supportedStreams":[${streams.joinToString(",")}]}}"""
    }

    fun dashCastLoadUrlJson(url: String, force: Boolean = true): String =
        """{"url":"${escapeJson(url)}","force":$force,"reload":false,"reload_time":0}"""

    fun mediaLoadLiveJson(
        requestId: Int,
        sessionId: String,
        streamUrl: String,
        contentType: String,
        title: String = "EntropicCast Live",
        isHlsTs: Boolean = true
    ): String {
        val hlsExtra = if (isHlsTs) ""","hlsVideoSegmentFormat":"ts"""" else ""
        return """{"type":"LOAD","requestId":$requestId,"sessionId":"${escapeJson(sessionId)}","autoplay":true,"currentTime":0,"media":{"contentId":"${escapeJson(streamUrl)}","streamType":"LIVE","contentType":"${escapeJson(contentType)}"$hlsExtra,"metadata":{"metadataType":0,"title":"${escapeJson(title)}"}}}"""
    }

    /** Chooses the active DashCast / custom web receiver namespace from a receiver's announced list. */
    fun pickWebReceiverNamespace(announcedNamespaces: List<String>): String {
        if (NS_DASHCAST_MADMOD in announcedNamespaces) return NS_DASHCAST_MADMOD
        if (NS_DASHCAST_OFFD in announcedNamespaces) return NS_DASHCAST_OFFD
        val custom = announcedNamespaces.firstOrNull {
            it.startsWith("urn:x-cast:") && !it.startsWith("urn:x-cast:com.google.cast.")
        }
        return custom ?: NS_DASHCAST_MADMOD
    }

    private fun writeTag(out: ByteArrayOutputStream, fieldNum: Int, wireType: Int) {
        writeVarint(out, ((fieldNum shl 3) or wireType).toLong())
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    private fun writeLengthDelimited(out: ByteArrayOutputStream, fieldNum: Int, data: ByteArray) {
        writeTag(out, fieldNum, 2)
        writeVarint(out, data.size.toLong())
        out.write(data)
    }

    private fun escapeJson(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                // RFC 8259: every remaining control char < U+0020 must be escaped too (L-2).
                else -> if (c < ' ') append("\\u%04x".format(java.util.Locale.ROOT, c.code)) else append(c)
            }
        }
    }
}
