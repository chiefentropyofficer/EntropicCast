package com.entropic.cast.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Plain-JVM verification gate for Google Cast v2 (`:8009`) Protobuf2 framing & JSON messages:
 *  - Required zero-valued varints (`protocol_version=0`, `payload_type=0`) MUST be emitted on wire
 *  - Length-prefixed round-trip encode/decode (UTF-8 JSON & binary payloads)
 *  - Multi-frame sequential stream decode
 *  - DashCast & Custom Web Receiver namespace selection & LIVE media LOAD JSON
 */
private var castFailures = 0

private fun assertCast(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { castFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. Protobuf2 required 0-valued fields must still serialize explicitly (tag 0x08 0x00 and 0x28 0x00)
    val msg = CastV2Protocol.CastMessage(
        protocolVersion = 0,
        sourceId = "sender-0",
        destinationId = "receiver-0",
        namespace = CastV2Protocol.NS_CONNECTION,
        payloadType = CastV2Protocol.PAYLOAD_STRING,
        payloadUtf8 = CastV2Protocol.connectJson()
    )
    val raw = CastV2Protocol.encodeProtobuf(msg)
    assertCast("Protobuf encodes tag 1 (protocol_version=0)", raw.size >= 2 && raw[0] == 0x08.toByte() && raw[1] == 0x00.toByte())

    val decoded = CastV2Protocol.decodeProtobuf(raw)
    assertCast(
        "Protobuf round-trip matches every field",
        decoded != null &&
            decoded.protocolVersion == 0 &&
            decoded.sourceId == "sender-0" &&
            decoded.destinationId == "receiver-0" &&
            decoded.namespace == CastV2Protocol.NS_CONNECTION &&
            decoded.payloadType == CastV2Protocol.PAYLOAD_STRING &&
            decoded.payloadUtf8 == CastV2Protocol.connectJson(),
        "$decoded"
    )

    // 2. Binary payload round-trip
    val binPayload = byteArrayOf(0x01, 0x02, 0xFE.toByte(), 0xFF.toByte())
    val binMsg = CastV2Protocol.CastMessage(
        sourceId = "sender-1",
        destinationId = "receiver-0",
        namespace = "urn:x-cast:com.google.cast.tp.deviceauth",
        payloadType = CastV2Protocol.PAYLOAD_BINARY,
        payloadBinary = binPayload
    )
    val binDec = CastV2Protocol.decodeProtobuf(CastV2Protocol.encodeProtobuf(binMsg))
    assertCast(
        "Binary payload round-trip exact",
        binDec != null && binDec.payloadType == CastV2Protocol.PAYLOAD_BINARY && binDec.payloadBinary?.contentEquals(binPayload) == true
    )

    // 3. 4-byte BE length-prefixed framing with multiple back-to-back messages
    val streamBuf = ByteArrayOutputStream()
    CastV2Protocol.writeFramed(streamBuf, msg)
    val launchMsg = CastV2Protocol.CastMessage(
        sourceId = "sender-0",
        destinationId = "receiver-0",
        namespace = CastV2Protocol.NS_RECEIVER,
        payloadUtf8 = CastV2Protocol.launchJson(requestId = 7, appId = CastV2Protocol.APP_DASHCAST)
    )
    CastV2Protocol.writeFramed(streamBuf, launchMsg)
    val framedBytes = streamBuf.toByteArray()
    val firstLen = ((framedBytes[0].toInt() and 0xFF) shl 24) or
        ((framedBytes[1].toInt() and 0xFF) shl 16) or
        ((framedBytes[2].toInt() and 0xFF) shl 8) or
        (framedBytes[3].toInt() and 0xFF)
    assertCast("4-byte BE length prefix matches protobuf payload size", firstLen == raw.size, "len=$firstLen vs ${raw.size}")

    val inp = ByteArrayInputStream(framedBytes)
    val rx1 = CastV2Protocol.readFramed(inp)
    val rx2 = CastV2Protocol.readFramed(inp)
    val rxEof = CastV2Protocol.readFramed(inp)
    assertCast("Stream readFramed decodes message #1", rx1?.namespace == CastV2Protocol.NS_CONNECTION)
    assertCast("Stream readFramed decodes message #2", rx2?.namespace == CastV2Protocol.NS_RECEIVER && rx2.payloadUtf8?.contains(CastV2Protocol.APP_DASHCAST) == true)
    assertCast("Stream readFramed returns null on clean EOF", rxEof == null)

    // 4. Namespace picker & JSON builders
    val dashNs = CastV2Protocol.pickWebReceiverNamespace(listOf("urn:x-cast:com.google.cast.media", CastV2Protocol.NS_DASHCAST_MADMOD))
    assertCast("Namespace picker prefers DashCast custom namespace", dashNs == CastV2Protocol.NS_DASHCAST_MADMOD, dashNs)

    val customNs = CastV2Protocol.pickWebReceiverNamespace(listOf("urn:x-cast:com.google.cast.media", "urn:x-cast:com.entropic.direct"))
    assertCast("Namespace picker selects custom non-google namespace", customNs == "urn:x-cast:com.entropic.direct", customNs)

    val fallbackNs = CastV2Protocol.pickWebReceiverNamespace(listOf("urn:x-cast:com.google.cast.media"))
    assertCast("Namespace picker falls back to DashCast default", fallbackNs == CastV2Protocol.NS_DASHCAST_MADMOD, fallbackNs)

    val dashJson = CastV2Protocol.dashCastLoadUrlJson("http://192.0.2.10:8088/direct", force = true)
    assertCast("DashCast URL JSON contains url & force=true", dashJson.contains("http://192.0.2.10:8088/direct") && dashJson.contains("\"force\":true"), dashJson)

    val loadHls = CastV2Protocol.mediaLoadLiveJson(
        requestId = 9,
        sessionId = "sess-123",
        streamUrl = "http://192.0.2.10:8088/live.m3u8",
        contentType = "application/vnd.apple.mpegurl",
        isHlsTs = true
    )
    assertCast(
        "Media LOAD JSON sets LIVE + hlsVideoSegmentFormat=ts",
        loadHls.contains("\"streamType\":\"LIVE\"") && loadHls.contains("\"hlsVideoSegmentFormat\":\"ts\"") && loadHls.contains("/live.m3u8"),
        loadHls
    )

    println(if (castFailures == 0) "CAST_V2_PROTOCOL G0: ALL PASS" else "CAST_V2_PROTOCOL G0: $castFailures FAILURE(S)")
    if (castFailures > 0) kotlin.system.exitProcess(1)
}
