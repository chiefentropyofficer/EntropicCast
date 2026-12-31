package com.entropic.cast.stream

/**
 * Plain-JVM G0 verification gate for Branch 2 EntropicDirect zero-buffer mirror protocol:
 *  - Aspect-cropped capture sizing (portrait & landscape, multiple of 8, <= pixel budget)
 *  - 12-byte binary frame packet header encoding & 4-byte Paint-ACK parsing
 *  - Dirty-rectangle detector (identical frame skip, tight cropped tile, full-frame promotion)
 *  - Paint-ACK PacingController (1-2 in-flight cap, adaptive quality, watchdog recovery)
 */
private var directFailures = 0

private fun assertDirect(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { directFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // --- 1. Aspect-cropped sizing ---
    val (pw, ph) = DirectFrameProtocol.computeCaptureSize(1080, 2340)
    assertDirect("Portrait 1080x2340 aligned to 8", pw % 8 == 0 && ph % 8 == 0, "${pw}x$ph")
    assertDirect("Portrait 1080x2340 stays portrait & <= 710K px", ph > pw && pw * ph <= 710_000, "${pw}x$ph=${pw * ph}")

    val (lw, lh) = DirectFrameProtocol.computeCaptureSize(2340, 1080)
    assertDirect("Landscape 2340x1080 swaps cleanly", lw == ph && lh == pw, "${lw}x$lh vs ${ph}x$pw")

    val (hdW, hdH) = DirectFrameProtocol.computeCaptureSize(1920, 1080)
    assertDirect("16:9 1920x1080 aligned to 8 & <= 710K px", hdW % 8 == 0 && hdH % 8 == 0 && hdW * hdH <= 710_000, "${hdW}x$hdH")

    // --- 2. Frame header + Paint-ACK wire format ---
    val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0xFF.toByte(), 0xD9.toByte())
    val pkt = DirectFrameProtocol.buildFramePacket(
        type = DirectFrameProtocol.TYPE_TILE_JPEG,
        frameId = 0x1234,
        x = 120,
        y = 340,
        w = 240,
        h = 160,
        jpegBytes = fakeJpeg
    )
    assertDirect("Frame packet length = 12 + jpeg", pkt.size == 12 + fakeJpeg.size, "size=${pkt.size}")
    assertDirect("Frame magic='E' and type=TILE", pkt[0] == DirectFrameProtocol.MAGIC_FRAME && pkt[1] == DirectFrameProtocol.TYPE_TILE_JPEG)
    assertDirect("Frame ID big-endian 0x1234", ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF) == 0x1234)
    assertDirect("Frame rect x=120,y=340,w=240,h=160",
        (((pkt[4].toInt() and 0xFF) shl 8) or (pkt[5].toInt() and 0xFF)) == 120 &&
            (((pkt[6].toInt() and 0xFF) shl 8) or (pkt[7].toInt() and 0xFF)) == 340 &&
            (((pkt[8].toInt() and 0xFF) shl 8) or (pkt[9].toInt() and 0xFF)) == 240 &&
            (((pkt[10].toInt() and 0xFF) shl 8) or (pkt[11].toInt() and 0xFF)) == 160
    )

    val ack = DirectFrameProtocol.parsePaintAck(byteArrayOf(0x41, 0x12, 0x34, 18))
    assertDirect("Parse 4-byte Paint-ACK", ack != null && ack.frameId == 0x1234 && ack.tvDecodeMs == 18)
    assertDirect("Reject invalid ACK magic", DirectFrameProtocol.parsePaintAck(byteArrayOf(0x99.toByte(), 0, 1, 5)) == null)

    // --- 3. Dirty-rectangle detector ---
    val w = 320; val h = 240
    val prev = IntArray(w * h) { 0xFF102030.toInt() }
    val same = prev.copyOf()
    assertDirect("Identical frames return null (skip static)", DirectFrameProtocol.findDirtyRect(prev, same, w, h) == null)

    val smallChange = prev.copyOf()
    for (yy in 40 until 64) {
        for (xx in 80 until 120) smallChange[yy * w + xx] = 0xFFFFFFFF.toInt()
    }
    val tile = DirectFrameProtocol.findDirtyRect(prev, smallChange, w, h)
    assertDirect("Small change produces cropped non-full tile", tile != null && !tile.isFullFrame && tile.x <= 80 && tile.y <= 40 && tile.x + tile.w >= 120 && tile.y + tile.h >= 64, "$tile")

    val bigChange = IntArray(w * h) { 0xFF000000.toInt() }
    val full = DirectFrameProtocol.findDirtyRect(prev, bigChange, w, h)
    assertDirect("Large change promotes to full frame", full != null && full.isFullFrame && full.w == w && full.h == h, "$full")

    // --- 4. Paint-ACK PacingController ---
    val pacer = DirectFrameProtocol.PacingController(initialQuality = 90)
    assertDirect("Pacer initially allows send", pacer.canSendNow(1000L))
    val id1 = pacer.allocateAndMarkSent(1000L)
    val id2 = pacer.allocateAndMarkSent(1010L)
    assertDirect("Pacer blocks 3rd in-flight frame (cap=2)", !pacer.canSendNow(1020L), "inFlight=${pacer.currentInFlight()}")
    val rtt1 = pacer.onPaintAck(DirectFrameProtocol.PaintAck(id1, 14), 1025L)
    assertDirect("Pacer computes exact 25ms RTT and frees slot", rtt1 == 25L && pacer.canSendNow(1026L), "rtt=$rtt1")
    // Simulate high RTT -> drops maxInFlight to 1 and reduces JPEG quality (never below MIN_QUALITY=82)
    var t = 2000L
    repeat(8) {
        val fid = pacer.allocateAndMarkSent(t)
        pacer.onPaintAck(DirectFrameProtocol.PaintAck(fid, 40), t + 140L)
        t += 150L
    }
    assertDirect(
        "High RTT tightens maxInFlight=1 and drops quality above crisp floor",
        pacer.maxInFlight == 1 && pacer.quality < 90 && pacer.quality >= DirectFrameProtocol.PacingController.MIN_QUALITY,
        "max=${pacer.maxInFlight} q=${pacer.quality}"
    )
    // Watchdog recovery after 500ms stall
    pacer.allocateAndMarkSent(t)
    assertDirect("Watchdog recovers after 500ms missing ACK", pacer.canSendNow(t + 500L))

    println(if (directFailures == 0) "ENTROPIC_DIRECT G0: ALL PASS" else "ENTROPIC_DIRECT G0: $directFailures FAILURE(S)")
    if (directFailures > 0) kotlin.system.exitProcess(1)
}
