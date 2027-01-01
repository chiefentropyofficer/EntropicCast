package com.entropic.cast.log

import java.io.File
import kotlin.system.exitProcess

/**
 * Plain-JVM regression gate for audit finding M-16:
 * the internal-storage master-log fallback must obey the same ~2 MiB rotation
 * cap as the MediaStore lane instead of growing unbounded (LogManager.kt).
 *
 * Exercises [LogManager.appendInternalRotating] directly against temp files:
 *  R1. Appends below the cap never rotate.
 *  R2. Crossing the cap rotates the file to `<name>.1` (exactly one prior
 *      generation is kept, so worst-case disk use is ~2x cap).
 *  R3. A second rotation replaces (not accumulates) the `.1` generation.
 *  R4. Content survives rotation into the `.1` file.
 */
private var failures = 0

private fun assertL(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

fun main() {
    val tmp = java.io.File(
        System.getProperty("java.io.tmpdir"),
        "entropiclog-${System.nanoTime()}"
    ).apply { mkdirs() }
    try {
        val cap = 64 * 1024L
        val chunk = "x".repeat(1024).toByteArray(Charsets.UTF_8)

        // R1: below-cap appends never rotate.
        val f1 = File(tmp, "master.txt")
        repeat(8) { LogManager.appendInternalRotating(f1, chunk, cap) }
        assertL("R1a: 8 KiB under a 64 KiB cap stays in one file", f1.length() == 8L * 1024, "len=${f1.length()}")
        assertL("R1b: no rotation artifact created below cap", !File(tmp, "master.txt.1").exists())

        // R2: crossing the cap rotates (pre-write threshold check), keeping one prior
        // generation. After 80 more KiB chunks the file has rotated at least twice;
        // the active file is whatever accumulated since the last rotation.
        repeat(80) { LogManager.appendInternalRotating(f1, chunk, cap) }
        val gen1 = File(tmp, "master.txt.1")
        assertL("R2a: rotation artifact .1 exists after crossing cap", gen1.exists())
        assertL("R2b: prior generation holds the pre-rotation content", gen1.length() > cap, "prev=${gen1.length()}")
        assertL(
            "R2c: total disk use bounded at ~2x cap (plus one chunk overshoot)",
            f1.length() + gen1.length() <= 2 * cap + 2L * 1024 + 1024,
            "active=${f1.length()} prev=${gen1.length()}"
        )
        assertL("R2d: active file is small again after the last rotation", f1.length() < cap, "len=${f1.length()}")

        // R3: a second rotation replaces the prior generation (no .2 accumulation).
        val prevLenBefore = gen1.length()
        repeat(80) { LogManager.appendInternalRotating(f1, chunk, cap) }
        assertL("R3a: still exactly one prior generation", !File(tmp, "master.txt.2").exists())
        assertL(
            "R3b: prior generation was replaced, not appended",
            gen1.length() <= prevLenBefore + 2L * 1024,
            "prev=${gen1.length()} before=$prevLenBefore"
        )
        assertL(
            "R3c: total disk use still bounded at ~2x cap after second rotation",
            f1.length() + gen1.length() <= 2 * cap + 2L * 1024 + 1024,
            "active=${f1.length()} prev=${gen1.length()}"
        )

        // R4: rotated content survives into the .1 file. Rotation is a pre-write
        // check, so the oversized append lands first and the NEXT small append
        // triggers the rotation that preserves it.
        val f4 = File(tmp, "survive.txt")
        val payload = "SENTINEL-CONTENT".toByteArray(Charsets.UTF_8)
        LogManager.appendInternalRotating(f4, payload, cap)
        LogManager.appendInternalRotating(f4, ByteArray(cap.toInt() + 1024) { 'y'.code.toByte() }, cap)
        LogManager.appendInternalRotating(f4, "z".toByteArray(Charsets.UTF_8), cap)
        val rotated = File(tmp, "survive.txt.1")
        assertL("R4a: rotation happened for survive.txt", rotated.exists())
        assertL(
            "R4b: pre-rotation sentinel content preserved in .1",
            rotated.readBytes().toString(Charsets.UTF_8).contains("SENTINEL-CONTENT")
        )
    } finally {
        tmp.deleteRecursively()
    }

    println(if (failures == 0) "LOG_MANAGER_ROTATION G0: ALL PASS" else "LOG_MANAGER_ROTATION G0: $failures FAILURE(S)")
    if (failures > 0) exitProcess(1)
}
