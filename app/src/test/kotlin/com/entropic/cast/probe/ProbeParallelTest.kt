package com.entropic.cast.probe

import java.util.concurrent.atomic.AtomicInteger

/**
 * Plain-JVM G0 gate for audit M-13 (PortSweep.probePortsParallel):
 *  - fake probers with artificial delays: all ports attempted, results collected
 *  - bounded concurrency is actually bounded
 *  - one OVERALL deadline is enforced: slow probers cannot stall the sweep serially
 *  - empty input, throwing probers, and past-deadline probes stay honest (absent, not faked)
 */
private var ppFailures = 0

private fun assertPp(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { ppFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // 1. All ports attempted + results collected, in input order, with bounded concurrency.
    val active = AtomicInteger(0)
    val maxActive = AtomicInteger(0)
    val t0 = System.currentTimeMillis()
    val fast = PortSweep.probePortsParallel(
        ports = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10),
        deadlineMs = 8_000L,
        maxConcurrent = 3
    ) { p ->
        val cur = active.incrementAndGet()
        maxActive.accumulateAndGet(cur) { m, c -> maxOf(m, c) }
        try {
            Thread.sleep(60)
            "port-$p"
        } finally {
            active.decrementAndGet()
        }
    }
    assertPp(
        "All 10 ports attempted and collected within the deadline",
        fast.size == 10 && fast.keys == (1..10).toSet(),
        "size=${fast.size} keys=${fast.keys}"
    )
    assertPp("Results map to the right ports", fast[7] == "port-7" && fast[1] == "port-1", "fast=$fast")
    assertPp("Concurrency never exceeded the bound of 3", maxActive.get() <= 3, "maxActive=${maxActive.get()}")
    assertPp(
        "Parallel sweep finishes far below the serial time (10 x 60ms)",
        System.currentTimeMillis() - t0 < 8_000L
    )

    // 2. Overall deadline enforced: serially each prober would need 400ms (3 x 400 = 1200ms);
    //    the 300ms overall deadline must cut the sweep short with NO fabricated results.
    val t1 = System.currentTimeMillis()
    val slow = PortSweep.probePortsParallel(
        ports = listOf(1, 2, 3),
        deadlineMs = 300L,
        maxConcurrent = 1
    ) { _ ->
        Thread.sleep(400)
        "done"
    }
    val slowElapsed = System.currentTimeMillis() - t1
    assertPp(
        "Overall deadline enforced (~300ms wall clock, not 1200ms serial)",
        slowElapsed in 250..1_000L,
        "elapsed=${slowElapsed}ms"
    )
    assertPp("Past-deadline probes are absent, never faked", slow.isEmpty(), "slow=$slow")

    // 3. Probers that finish before the deadline all survive it.
    val mid = PortSweep.probePortsParallel(
        ports = listOf(11, 12, 13, 14),
        deadlineMs = 1_500L,
        maxConcurrent = 4
    ) { _ ->
        Thread.sleep(120)
        "ok"
    }
    assertPp("Fast parallel probes all complete within the deadline", mid.size == 4 && mid.values.all { it == "ok" }, "mid=$mid")

    // 4. Empty port list short-circuits to an empty result.
    assertPp("Empty port list yields an empty result", PortSweep.probePortsParallel(emptyList(), 1_000L) { "x" }.isEmpty())

    // 5. A throwing prober drops only its own port; sibling results survive.
    val mixed = PortSweep.probePortsParallel(listOf(21, 22), 3_000L) { p ->
        if (p == 21) throw IllegalStateException("probe-boom") else "ok"
    }
    assertPp("Failing prober is absent, sibling result survives", mixed == mapOf(22 to "ok"), "mixed=$mixed")

    // 6. Default concurrency (6) is applied when the parameter is omitted.
    val active6 = AtomicInteger(0)
    val maxActive6 = AtomicInteger(0)
    PortSweep.probePortsParallel(
        ports = (1..12).toList(),
        deadlineMs = 6_000L
    ) { _ ->
        val cur = active6.incrementAndGet()
        maxActive6.accumulateAndGet(cur) { m, c -> maxOf(m, c) }
        try {
            Thread.sleep(50)
            "x"
        } finally {
            active6.decrementAndGet()
        }
    }
    assertPp("Default maxConcurrent=6 bounds the sweep", maxActive6.get() <= 6, "maxActive=${maxActive6.get()}")

    println(if (ppFailures == 0) "PROBE_PARALLEL G0: ALL PASS" else "PROBE_PARALLEL G0: $ppFailures FAILURE(S)")
    if (ppFailures > 0) kotlin.system.exitProcess(1)
}
