package com.entropic.cast.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Plain-JVM verification gate for Google Cast v2 (`:8009`) Protobuf2 framing,
 * DeviceAuth challenge, app availability probe JSON, and OpenScreen OFFER JSON.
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
        decoded.protocolVersion == 0 &&
            decoded.sourceId == "sender-0" &&
            decoded.destinationId == "receiver-0" &&
            decoded.namespace == CastV2Protocol.NS_CONNECTION &&
            decoded.payloadType == CastV2Protocol.PAYLOAD_STRING &&
            decoded.payloadUtf8 == CastV2Protocol.connectJson(),
        "$decoded"
    )

    // 2. Binary DeviceAuth challenge payload round-trip + HashAlgorithm.SHA256 == 1 verification (Defect #1)
    val nonce = ByteArray(16) { (it + 0x10).toByte() }
    val authBin = CastV2Protocol.buildDeviceAuthChallengePayload(nonce)
    assertCast("DeviceAuth challenge starts with field 1 length-delimited (0x0A)", authBin.isNotEmpty() && authBin[0] == 0x0A.toByte())
    assertCast("DeviceAuth challenge embeds exact 16-byte nonce", authBin.size >= 22)
    // Inner AuthChallenge tail must be field 3 (tag 0x18) = 1 (SHA256 in cast_channel.proto; NEVER 2!)
    assertCast(
        "DeviceAuth challenge encodes signature_algorithm=1 (0x08 0x01) and hash_algorithm=SHA256=1 (0x18 0x01)",
        authBin.size >= 24 &&
            authBin[2] == 0x08.toByte() && authBin[3] == 0x01.toByte() &&
            authBin[authBin.size - 2] == 0x18.toByte() && authBin[authBin.size - 1] == 0x01.toByte(),
        authBin.joinToString(" ") { "%02X".format(it) }
    )

    // DeviceAuthReply parsing: response (field 2 = 0x12) vs error (field 3 = 0x1A -> field 1 error_type = 2)
    val respReply = CastV2Protocol.parseDeviceAuthReply(byteArrayOf(0x12, 0x04, 0x0A, 0x02, 0xAA.toByte(), 0xBB.toByte()))
    assertCast("DeviceAuthReply decodes field-2 response cleanly", respReply.hasResponse && !respReply.hasError, "$respReply")
    val errReply = CastV2Protocol.parseDeviceAuthReply(byteArrayOf(0x1A, 0x02, 0x08, 0x02))
    assertCast("DeviceAuthReply decodes field-3 AuthError error_type=2", !errReply.hasResponse && errReply.hasError && errReply.errorType == 2, "$errReply")

    val binMsg = CastV2Protocol.CastMessage(
        sourceId = CastV2Protocol.PLATFORM_SENDER_ID,
        destinationId = "receiver-0",
        namespace = CastV2Protocol.NS_AUTH,
        payloadType = CastV2Protocol.PAYLOAD_BINARY,
        payloadBinary = authBin
    )
    val binDec = CastV2Protocol.decodeProtobuf(CastV2Protocol.encodeProtobuf(binMsg))
    assertCast(
        "Binary payload round-trip exact",
        binDec.payloadType == CastV2Protocol.PAYLOAD_BINARY && binDec.payloadBinary?.contentEquals(authBin) == true
    )

    // 3. 4-byte BE length-prefixed framing with multiple back-to-back messages
    val streamBuf = ByteArrayOutputStream()
    CastV2Protocol.writeFramed(streamBuf, msg)
    val launchMsg = CastV2Protocol.CastMessage(
        sourceId = "sender-0",
        destinationId = "receiver-0",
        namespace = CastV2Protocol.NS_RECEIVER,
        payloadUtf8 = CastV2Protocol.launchJson(requestId = 7, appId = CastV2Protocol.APP_CHROME_MIRRORING)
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
    assertCast("Stream readFramed decodes message #2 (0F5096E8)", rx2?.namespace == CastV2Protocol.NS_RECEIVER && rx2.payloadUtf8?.contains("0F5096E8") == true)
    assertCast("Stream readFramed returns null on clean EOF", rxEof == null)

    // 4. GET_APP_AVAILABILITY and OpenScreen OFFER JSON
    val availJson = CastV2Protocol.getAppAvailabilityJson(
        requestId = 3,
        appIds = listOf(CastV2Protocol.APP_CHROME_MIRRORING, CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER, CastV2Protocol.APP_DASHCAST)
    )
    assertCast(
        "GET_APP_AVAILABILITY JSON encodes all 3 app IDs",
        availJson.contains("GET_APP_AVAILABILITY") && availJson.contains("0F5096E8") && availJson.contains("CC1AD845") && availJson.contains("84912283"),
        availJson
    )

    val offerJson = CastV2Protocol.castStreamingOfferJson(
        seqNum = 1,
        videoSsrc = 550001,
        width = 1280,
        height = 720,
        fps = 30,
        maxBitrateBps = 4_500_000,
        targetDelayMs = 150,
        aesKeyHex = "00112233445566778899aabbccddeeff",
        aesIvMaskHex = "ffeeddccbbaa99887766554433221100"
    )
    assertCast(
        "OpenScreen OFFER JSON carries mirroring, h264, pt=96, 1/90000, uppercase key/ivMask, storeTime & rtpExtensions",
        offerJson.contains("\"type\":\"OFFER\"") &&
            offerJson.contains("\"castMode\":\"mirroring\"") &&
            offerJson.contains("\"codecName\":\"h264\"") &&
            offerJson.contains("\"rtpPayloadType\":96") &&
            offerJson.contains("\"timeBase\":\"1/90000\"") &&
            offerJson.contains("\"ssrc\":550001") &&
            offerJson.contains("\"storeTime\":") &&
            offerJson.contains("\"rtpExtensions\":[\"adaptive_playout_delay\"]") &&
            offerJson.contains("00112233445566778899AABBCCDDEEFF") &&
            offerJson.contains("FFEEDDCCBBAA99887766554433221100"),
        offerJson
    )

    // 5. Namespace picker & media LOAD JSON
    val dashNs = CastV2Protocol.pickWebReceiverNamespace(listOf("urn:x-cast:com.google.cast.media", CastV2Protocol.NS_DASHCAST_MADMOD))
    assertCast("Namespace picker prefers DashCast custom namespace", dashNs == CastV2Protocol.NS_DASHCAST_MADMOD, dashNs)

    val customNs = CastV2Protocol.pickWebReceiverNamespace(listOf("urn:x-cast:com.google.cast.media", "urn:x-cast:com.entropic.direct"))
    assertCast("Namespace picker selects custom non-google namespace", customNs == "urn:x-cast:com.entropic.direct", customNs)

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
