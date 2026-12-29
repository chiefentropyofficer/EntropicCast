package com.entropic.cast.stream

/**
 * Small bounded ByteArray pool for steady-state AirPlay frame framing (D6).
 * Buffers larger than [maxBufferBytes] are released to GC instead of retained.
 */
internal class SessionBufferPool(
    private val maxPooled: Int = 6,
    private val maxBufferBytes: Int = 512 * 1024
) {
    private val lock = Any()
    private val pool = ArrayList<ByteArray>(maxPooled)

    fun borrow(minSize: Int): ByteArray {
        val needed = minSize.coerceAtLeast(MIN_BUFFER_BYTES)
        synchronized(lock) {
            var bestIdx = -1
            var bestLen = Int.MAX_VALUE
            for (i in 0 until pool.size) {
                val len = pool[i].size
                if (len >= needed && len < bestLen) {
                    bestIdx = i
                    bestLen = len
                }
            }
            if (bestIdx >= 0) {
                return pool.removeAt(bestIdx)
            }
        }
        return ByteArray(roundUpChunk(needed))
    }

    fun release(buf: ByteArray) {
        if (buf.isEmpty() || buf.size > maxBufferBytes) return
        synchronized(lock) {
            if (pool.size < maxPooled) {
                pool.add(buf)
                return
            }
            var smallestIdx = 0
            for (i in 1 until pool.size) {
                if (pool[i].size < pool[smallestIdx].size) smallestIdx = i
            }
            if (buf.size > pool[smallestIdx].size) {
                pool[smallestIdx] = buf
            }
        }
    }

    fun clear() {
        synchronized(lock) { pool.clear() }
    }

    private fun roundUpChunk(size: Int): Int {
        val rem = size % CHUNK_BYTES
        return if (rem == 0) size else size + (CHUNK_BYTES - rem)
    }

    companion object {
        private const val MIN_BUFFER_BYTES = 16 * 1024
        private const val CHUNK_BYTES = 4 * 1024
    }
}
