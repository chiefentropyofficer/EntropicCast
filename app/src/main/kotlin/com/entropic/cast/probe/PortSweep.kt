package com.entropic.cast.probe

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Bounded-concurrency parallel port prober with one overall wall-clock deadline
 * (audit M-13).
 *
 * The per-port HTTP probe loop used to run serially: 1300 ms connect + 1500 ms read
 * per open port, one after another — a host with 20-25 TCP-open-but-silent daemons
 * stalled the probe 30-70 s. This helper probes up to [maxConcurrent] ports at a time
 * and returns when either everything finished or the overall deadline expired.
 *
 * Per-socket timeouts remain the caller's business (injected via [prober]); this helper
 * only bounds concurrency and total wall-clock time and collects whatever completed.
 */
object PortSweep {

    /**
     * Probes every port in [ports] (each attempted exactly once, in parallel).
     *
     * @param ports port numbers to probe
     * @param deadlineMs overall wall-clock budget; probes that have not finished by the
     *        deadline are cancelled and are simply absent from the result (never a fake value)
     * @param maxConcurrent upper bound of concurrently running probes (default 6)
     * @param prober blocking probe for one port; owns its own per-socket timeouts; a
     *        thrown exception drops that port from the result without failing the sweep
     * @return port -> result for every probe that completed within the deadline,
     *         in [ports] iteration order
     */
    fun <T> probePortsParallel(
        ports: Collection<Int>,
        deadlineMs: Long,
        maxConcurrent: Int = 6,
        prober: (Int) -> T
    ): Map<Int, T> {
        if (ports.isEmpty()) return emptyMap()
        val concurrency = maxConcurrent.coerceIn(1, ports.size)
        val results = ConcurrentHashMap<Int, T>()
        val pool = Executors.newFixedThreadPool(concurrency) { r ->
            Thread(r, "port-sweep-probe").apply { isDaemon = true }
        }
        try {
            val futures = ports.map { p -> pool.submit { runCatching { results[p] = prober(p) } } }
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs)
            for (f in futures) {
                val remainingNs = deadlineNs - System.nanoTime()
                if (remainingNs <= 0L) {
                    futures.forEach { it.cancel(true) }
                    break
                }
                try {
                    f.get(remainingNs, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    futures.forEach { it.cancel(true) }
                    break
                } catch (_: Throwable) {
                    // Timeout, CancellationException, or ExecutionException — drop this port.
                }
            }
        } finally {
            pool.shutdownNow()
        }
        val out = LinkedHashMap<Int, T>(results.size)
        for (p in ports) results[p]?.let { out[p] = it }
        return out
    }
}
