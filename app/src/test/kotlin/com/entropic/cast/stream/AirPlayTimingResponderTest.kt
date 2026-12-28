package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLogEntry

/**
 * G0 gate for AirPlayTimingResponder - golden byte fixtures, no sockets.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 *
 * Fixtures anchored to verified receiver behavior:
 *  - UxPlay raop_ntp.c L583-619: 32-byte request, header 80 D2 00 07, send time at 24.
 *  - UxPlay raop_ntp.c L644-670: reply parse offsets 8/16/24.
 *  - UxPlay raop_ntp.c L713-740: 8-slot echo ring + duplicate-transmit rejection.
 *  - openairplay spec 8.3: classic 48-byte NTP v4, flags 0x24, reference ID AIRP.
 */

private var failures = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

private fun be64(b: ByteArray, off: Int, v: Long) {
    for (i in 0 until 8) b[off + i] = ((v ushr (56 - 8 * i)) and 0xFF).toByte()
}

private fun readBe64(b: ByteArray, off: Int): Long {
    var v = 0L
    for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
    return v
}

private fun bytesEq(a: ByteArray, b: ByteArray): Boolean =
    a.size == b.size && a.indices.all { a[it] == b[it] }

private fun raopRequest(seq: ByteArray, sendTs: Long): ByteArray {
    val r = ByteArray(32)
    r[0] = 0x80.toByte(); r[1] = 0xD2.toByte(); r[2] = 0x00.toByte(); r[3] = 0x07.toByte()
    System.arraycopy(seq, 0, r, 4, 4)
    be64(r, 24, sendTs)
    return r
}

fun main() {
    val responder = AirPlayTimingResponder(onLog = { _: ProbeLogEntry -> })

    // ---------------------------------------------------------- 1. RAOP fixture
    val seq = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte())
    val req = raopRequest(seq, 0x1122334455667788L)
    val recvQ = 0x0000000100000005L
    val xmitQ = 0x0000000100000009L
    val reply = responder.buildReply(req, req.size, recvQ, xmitQ)
    check("RAOP reply non-null", reply != null)
    if (reply != null) {
        check("RAOP reply is 32 bytes", reply.size == 32, "got ${reply.size}")
        check("RAOP reply header 80 D3 00 07",
            reply[0] == 0x80.toByte() && reply[1] == 0xD3.toByte() &&
                reply[2] == 0x00.toByte() && reply[3] == 0x07.toByte())
        check("RAOP reply echoes request bytes 4-7 (sequence)",
            bytesEq(reply.copyOfRange(4, 8), req.copyOfRange(4, 8)))
        check("RAOP reply echo at 8 = request send time at 24, verbatim",
            bytesEq(reply.copyOfRange(8, 16), req.copyOfRange(24, 32)))
        check("RAOP reply receive time at 16", readBe64(reply, 16) == recvQ)
        check("RAOP reply transmit time at 24", readBe64(reply, 24) == xmitQ)
        check("RAOP transmit >= receive", xmitQ >= recvQ)
    }

    // ------------------------------------------------- 2. Classic NTP v4 fixture
    val c48 = ByteArray(48)
    c48[0] = 0x23.toByte() // LI=0, VN=4, mode=3 (client)
    be64(c48, 40, 0x1234567890ABCDEFL) // their transmit timestamp
    val creply = responder.buildReply(c48, 48, recvQ, xmitQ)
    check("Classic reply non-null", creply != null)
    if (creply != null) {
        check("Classic reply is 48 bytes", creply.size == 48, "got ${creply.size}")
        check("Classic flags 0x24 (LI=0, VN=4, mode=4 server)", creply[0] == 0x24.toByte())
        check("Classic stratum 1, poll 2, precision 0",
            creply[1] == 0x01.toByte() && creply[2] == 0x02.toByte() && creply[3] == 0x00.toByte())
        check("Classic reference ID AIRP", String(creply, 12, 4, Charsets.US_ASCII) == "AIRP")
        check("Classic origin at 24 = request transmit at 40",
            bytesEq(creply.copyOfRange(24, 32), c48.copyOfRange(40, 48)))
        check("Classic receive at 32", readBe64(creply, 32) == recvQ)
        check("Classic transmit at 40", readBe64(creply, 40) == xmitQ)
        check("Classic root delay/dispersion and reference ts zero",
            creply.copyOfRange(4, 12).all { it == 0.toByte() } &&
                creply.copyOfRange(16, 24).all { it == 0.toByte() })
    }

    // --------------------------------------- 3. 64-byte extension variant (defensive)
    val c64 = c48.copyOf(64)
    for (i in 48 until 64) c64[i] = (i + 1).toByte() // distinct extension bytes
    val ereply = responder.buildReply(c64, 64, recvQ, xmitQ)
    check("Extension reply non-null", ereply != null)
    if (ereply != null) {
        check("Extension reply is 64 bytes", ereply.size == 64, "got ${ereply.size}")
        check("Extension bytes 48-63 echoed verbatim",
            bytesEq(ereply.copyOfRange(48, 64), c64.copyOfRange(48, 64)))
        check("Extension NTP fields unchanged",
            ereply[0] == 0x24.toByte() && String(ereply, 12, 4, Charsets.US_ASCII) == "AIRP")
    }

    // ---------------------------------------------------------- 4. Negatives
    check("20-byte datagram ignored", responder.buildReply(ByteArray(20), 20, recvQ, xmitQ) == null)
    check("32-byte datagram without D2 marker ignored",
        responder.buildReply(ByteArray(32), 32, recvQ, xmitQ) == null)

    // ---------------- 5. Classic mirroring NTP (short 32-byte v4 client poll)
    // openairplay spec 8.3: the receiver NTP-polls the sender's UDP 7010 with a
    // 32-byte v4 client packet; the reply is the 48-byte v4 server form, origin
    // = their transmit (the spec's own reply example carries flags 0x24, AIRP).
    val m32 = ByteArray(32)
    m32[0] = 0x23.toByte() // LI=0, VN=4, mode=3 (client)
    be64(m32, 24, 0x1C4C8AC5DB5L) // their transmit timestamp (spec example bytes)
    val mreply = responder.buildReply(m32, 32, recvQ, xmitQ)
    check("Mirroring 32B NTP poll answered", mreply != null)
    if (mreply != null) {
        check("Mirroring reply is 48 bytes", mreply.size == 48, "got ${mreply.size}")
        check("Mirroring flags 0x24 (v4 server)", mreply[0] == 0x24.toByte())
        check("Mirroring stratum 1 + AIRP",
            mreply[1] == 0x01.toByte() && String(mreply, 12, 4, Charsets.US_ASCII) == "AIRP")
        check("Mirroring origin at 24 = short-form transmit at 24",
            bytesEq(mreply.copyOfRange(24, 32), m32.copyOfRange(24, 32)))
        check("Mirroring receive at 32, transmit at 40",
            readBe64(mreply, 32) == recvQ && readBe64(mreply, 40) == xmitQ)
    }
    val mBadMode = ByteArray(32)
    mBadMode[0] = 0x22.toByte() // VN=4 but mode 2 - not a client poll
    check("32-byte datagram with wrong mode ignored",
        responder.buildReply(mBadMode, 32, recvQ, xmitQ) == null)
    val raopAgain = responder.buildReply(req, req.size, recvQ, xmitQ)
    check("RAOP 80 D2 form keeps priority (80 D3 reply)",
        raopAgain != null && raopAgain.size == 32 && raopAgain[1] == 0xD3.toByte())

    // --------------------- 6. Ring compatibility (UxPlay 8-slot validator simulation)
    var ringOk = true
    val xmits = HashSet<Long>()
    for (i in 1..8) {
        val ts = i.toLong() shl 32 // distinct send timestamps
        val q = raopRequest(seq, ts)
        val rq = 0x100L * i + 5
        val xq = 0x100L * i + 6
        val rep = responder.buildReply(q, q.size, rq, xq) ?: break
        if (readBe64(rep, 8) != ts) ringOk = false // echo must match THIS request exactly
        xmits.add(readBe64(rep, 24))
    }
    check("All 8 echoes match their own request send time (ring-validated)", ringOk)
    check("All 8 reply transmit timestamps distinct (no duplicate rejection)", xmits.size == 8)

    // Distinct-transmit guarantee under a burst: same recv word 8 times in a row
    var prev = Long.MIN_VALUE
    var burstDistinct = true
    repeat(8) {
        val s = responder.nextXmitQ(12345L)
        if (s <= prev) burstDistinct = false
        prev = s
    }
    check("Burst of 8 identical recv stamps yields strictly distinct transmits", burstDistinct)

    // ---------------------------------------------------------- 7. Q32.32 conversion
    check("q3232(0) == 0", AirPlayTimingResponder.q3232(0L) == 0L)
    check("q3232(500ms) == 0x80000000 fraction", AirPlayTimingResponder.q3232(500_000_000L) == 0x80000000L)
    check("q3232(1.5s) == 1s + half fraction",
        AirPlayTimingResponder.q3232(1_500_000_000L) == (1L shl 32) or 0x80000000L)
    check("q3232(2s) == 2s exactly", AirPlayTimingResponder.q3232(2_000_000_000L) == (2L shl 32))
    check("q3232 monotonic across one audio frame period",
        AirPlayTimingResponder.q3232(23_219_954L) > AirPlayTimingResponder.q3232(0L))

    println(if (failures == 0) "AIRTIMING G0: ALL PASS" else "AIRTIMING G0: $failures FAILURE(S)")
    if (failures > 0) kotlin.system.exitProcess(1)
}
