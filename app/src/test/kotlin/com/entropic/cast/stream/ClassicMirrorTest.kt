package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLogEntry

/**
 * G0 gate for ClassicMirrorClient - request bytes and the POST /stream binary
 * plist body, verified with an independent bplist00 reader implemented right
 * here (stdlib only, no sockets, no plist library).
 *
 * Fixtures anchored to the openairplay spec (screen mirroring, HTTP requests):
 *  - GET /stream.xml: bare request, Content-Length: 0.
 *  - POST /stream: X-Apple-Device-ID header + binary plist with deviceID,
 *    sessionID, version, latencyMs, fpsInfo, timestampInfo (param1/param2
 *    omitted - the spec marks them optional, we send no FairPlay material).
 */

private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

private fun readBe64(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
    return v
}

/**
 * The name values of the spec's named-entry lists (fpsInfo/timestampInfo):
 * each entry is a single-key dict whose key is always name.
 */
private fun nameListOf(entries: Any?): List<String?>? =
    (entries as? List<*>)?.map { (it as? Map<*, *>)?.get("name") as? String }

/**
 * Minimal bplist00 reader: ASCII strings, integers, arrays, dicts - enough to
 * independently round-trip everything BinaryPlist writes for this schema.
 */
private class BpReader(private val b: ByteArray) {
    private val s = b.size
    // Trailer (last 32 bytes): 5 pad, sortVersion, offsetIntSize, objectRefSize,
    // numObjects(8), topObject(8), offsetTableOffset(8).
    private val offsetSize = u8(b, s - 26)
    private val refSize = u8(b, s - 25)
    private val numObjects = readBe64(b, s - 24).toInt()
    private val top = readBe64(b, s - 16).toInt()
    private val tableOff = readBe64(b, s - 8).toInt()
    val objectCount: Int get() = numObjects

    init {
        check("plist magic bplist00", String(b, 0, 8, Charsets.US_ASCII) == "bplist00")
    }

    private fun objOff(i: Int): Int {
        var v = 0
        for (k in 0 until offsetSize) v = (v shl 8) or u8(b, tableOff + i * offsetSize + k)
        return v
    }

    private fun ref(at: Int): Int {
        var v = 0
        for (k in 0 until refSize) v = (v shl 8) or u8(b, at + k)
        return v
    }

    private fun count(marker: Int, off: Int): Pair<Int, Int> {
        val nib = marker and 0x0F
        if (nib != 0x0F) return nib to off + 1
        val intMarker = u8(b, off + 1)
        val sz = 1 shl (intMarker and 0x0F)
        var v = 0
        for (k in 0 until sz) v = (v shl 8) or u8(b, off + 2 + k)
        return v to off + 2 + sz
    }

    fun parse(off: Int): Any? {
        val marker = u8(b, off)
        return when {
            marker and 0xF0 == 0x10 -> { // integer: 1/2/4-byte unsigned, 8-byte signed (Apple format)
                val sz = 1 shl (marker and 0x0F)
                var v = 0L
                for (k in 0 until sz) v = (v shl 8) or u8(b, off + 1 + k).toLong()
                v // 8-byte accumulation lands in Long range with sign intact
            }
            marker and 0xF0 == 0x50 -> { // ASCII string
                val (n, after) = count(marker, off)
                String(b, after, n, Charsets.US_ASCII)
            }
            marker and 0xF0 == 0xA0 -> { // array
                val (n, after) = count(marker, off)
                (0 until n).map { parse(objOff(ref(after + it * refSize))) }
            }
            marker and 0xF0 == 0xD0 -> { // dict: key refs then value refs
                val (n, after) = count(marker, off)
                val keys = (0 until n).map { parse(objOff(ref(after + it * refSize))) as String }
                val values = (0 until n).map { parse(objOff(ref(after + (n + it) * refSize))) }
                keys.zip(values).toMap()
            }
            else -> null
        }
    }

    fun top(): Any? = parse(objOff(top))
}

fun main() {
    val client = ClassicMirrorClient(onLog = { _: ProbeLogEntry -> })

    // ------------------------------------------------- 1. GET /stream.xml bytes
    val get = client.buildGetStreamXmlRequest("192.0.2.1", 7100)
    val getText = String(get, Charsets.US_ASCII)
    check("GET starts with method line", getText.startsWith("GET /stream.xml HTTP/1.1\r\n"))
    check("GET has Host header", getText.contains("Host: 192.0.2.1:7100\r\n"))
    check("GET carries empty body and ends with blank line", getText.endsWith("Content-Length: 0\r\n\r\n"))

    // ------------------------------------------------- 2. POST /stream request
    val deviceId = 0xA4D1D2800B68L
    val sessionId = -808788724L
    val plist = client.buildStreamPlist(deviceId, sessionId, 90)
    val post = client.buildPostStreamRequest("192.0.2.1", 7100, "a4d1d2800b68", plist)
    val postText = String(post, 0, post.size - plist.size, Charsets.US_ASCII)
    check("POST starts with method line", postText.startsWith("POST /stream HTTP/1.1\r\n"))
    check("POST has device header", postText.contains("X-Apple-Device-ID: 0xa4d1d2800b68\r\n"))
    check("POST Content-Length matches body",
        postText.contains("Content-Length: ${plist.size}\r\n"), "plist=${plist.size}B")
    check("POST declares binary-plist Content-Type",
        postText.contains("Content-Type: application/x-apple-binary-plist\r\n"))
    check("POST body appended verbatim",
        post.copyOfRange(post.size - plist.size, post.size).contentEquals(plist))

    // ------------------------------------------------- 3. The binary plist body
    val reader = BpReader(plist)
    val root = reader.top() as? Map<*, *>
    check("Plist root is a dict with the 6 spec fields",
        root != null && root.size == 6, "got ${root?.keys}")
    if (root != null) {
        // Values hoisted into locals: detail strings then carry plain $x templates,
        // never a double-quoted map access nested inside a string template.
        val devId = root["deviceID"]
        val sesId = root["sessionID"]
        val latMs = root["latencyMs"]
        val ver = root["version"]
        check("deviceID round-trips as 48-bit integer", devId == deviceId, "got $devId")
        check("sessionID round-trips as negative int", sesId == sessionId, "got $sesId")
        check("latencyMs is 90", latMs == 90L, "got $latMs")
        check("version is 220.68", ver == "220.68", "got $ver")
        val fpsNames = nameListOf(root["fpsInfo"])
        check("fpsInfo has the spec's 8 named entries",
            fpsNames == ClassicMirrorClient.FPS_INFO_NAMES,
            "got $fpsNames")
        val tsNames = nameListOf(root["timestampInfo"])
        check("timestampInfo has the spec's 7 named entries",
            tsNames == ClassicMirrorClient.TIMESTAMP_INFO_NAMES,
            "got $tsNames")
        check("No FairPlay param1/param2 keys",
            !root.containsKey("param1") && !root.containsKey("param2"))
    }
    check("Object table is ref-addressable (single-byte refs)", reader.objectCount in 2..255,
        "got ${reader.objectCount}")

    // --------------------------------------------- 4. Generated identifiers
    val hex = ClassicMirrorClient.deviceIdHex
    check("Device id is 12 lowercase hex chars", hex.length == 12 && hex.all { it in "0123456789abcdef" }, hex)
    check("Device id is locally administered unicast (first byte 02)", hex.startsWith("02"))
    check("Device id hex/long agree",
        ClassicMirrorClient.deviceIdLong() == hex.chunked(2).fold(0L) { a, h -> (a shl 8) or h.toLong(16) })
    val sid = ClassicMirrorClient.newSessionId()
    check("Session id is a negative int32-like value",
        sid in Int.MIN_VALUE.toLong()..-1L, "got $sid")
    check("Session ids strictly decrease (distinct)",
        ClassicMirrorClient.newSessionId() < sid)

    println(if (failures == 0) "CLASSICMIRROR G0: ALL PASS" else "CLASSICMIRROR G0: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
