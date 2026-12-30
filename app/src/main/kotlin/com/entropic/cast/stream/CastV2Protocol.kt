package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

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

    private const val MAX_PACKET_BYTES: Int = 512 * 1024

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

    /** Reads one 4-byte-prefixed CastMessage from [input], returning null on clean EOF. */
    fun readFramed(input: InputStream): CastMessage? {
        val hdr = ByteArray(4)
        var got = 0
        while (got < 4) {
            val n = input.read(hdr, got, 4 - got)
            if (n < 0) {
                if (got == 0) return null
                throw EOFException("Truncated CastMessage length header ($got/4)")
            }
            got += n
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
        while (off < len) {
            val n = input.read(body, off, len - off)
            if (n < 0) throw EOFException("Truncated CastMessage body ($off/$len)")
            off += n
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
                    val len = readVarint().toInt().coerceAtLeast(0)
                    val end = (pos + len).coerceAtMost(bytes.size)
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
    fun buildDeviceAuthChallengePayload(nonce: ByteArray): ByteArray {
        val challenge = ByteArrayOutputStream(32)
        // field 1: signature_algorithm = 1 (RSASSA_PKCS1v15)
        writeTag(challenge, 1, 0)
        writeVarint(challenge, SIG_ALG_RSASSA_PKCS1V15)
        // field 2: sender_nonce (16 random bytes)
        writeLengthDelimited(challenge, 2, nonce)
        // field 3: hash_algorithm = 1 (SHA256; SHA1=0, SHA256=1 in cast_channel.proto)
        writeTag(challenge, 3, 0)
        writeVarint(challenge, HASH_ALG_SHA256)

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
                    val len = lenL.toInt().coerceAtLeast(0)
                    val end = (pos + len).coerceAtMost(bytes.size)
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
                else -> append(c)
            }
        }
    }
}
