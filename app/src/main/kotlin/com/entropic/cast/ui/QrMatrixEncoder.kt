package com.entropic.cast.ui

/**
 * Pure-Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L, Versions 1..6)
 * with zero third-party or Android dependencies so Universal Browser Mirror URLs
 * (`http://<phoneIp>:8088/direct`) can render crisp scannable QR codes offline.
 *
 * Note: Currently exercised by `UniversalLaunchersAndQrTest` and `QrDecodabilityTest`
 * while `ProbeFlowDialogs` renders the mirror URL as selectable text with a Copy button.
 */
object QrMatrixEncoder {

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is QrMatrix) return false
            return size == other.size && modules.contentEquals(other.modules)
        }

        override fun hashCode(): Int = 31 * size + modules.contentHashCode()
    }

    // Version 1..6 Level L parameters: (version, totalCodewords, ecCodewordsPerBlock, alignmentCenters)
    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val ecCodewords: Int,
        val numBlocks: Int,
        val alignCenters: IntArray
    )

    private val SPECS = arrayOf(
        VersionSpec(1, 26, 7, 1, intArrayOf()),
        VersionSpec(2, 44, 10, 1, intArrayOf(6, 18)),
        VersionSpec(3, 70, 15, 1, intArrayOf(6, 22)),
        VersionSpec(4, 100, 20, 1, intArrayOf(6, 26)),
        VersionSpec(5, 134, 26, 1, intArrayOf(6, 30)),
        VersionSpec(6, 172, 18, 2, intArrayOf(6, 34))
    )

    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    fun encode(text: String): QrMatrix? {
        val dataBytes = text.toByteArray(Charsets.UTF_8)
        // Byte mode: 4-bit mode (0100) + 8-bit length + 8*N bits (+ up to 4-bit terminator, truncated if at capacity)
        val requiredBits = 4 + 8 + dataBytes.size * 8
        val spec = SPECS.firstOrNull { (it.totalCodewords - it.ecCodewords * it.numBlocks) * 8 >= requiredBits }
            ?: return null

        val dataCapacity = spec.totalCodewords - spec.ecCodewords * spec.numBlocks
        val bitBuf = BitBuffer()
        bitBuf.append(0b0100, 4) // Byte mode
        bitBuf.append(dataBytes.size, 8)
        for (b in dataBytes) bitBuf.append(b.toInt() and 0xFF, 8)

        val capacityBits = dataCapacity * 8
        val termBits = minOf(4, capacityBits - bitBuf.size)
        if (termBits > 0) bitBuf.append(0, termBits)
        while (bitBuf.size % 8 != 0) bitBuf.append(0, 1)

        var padToggle = false
        while (bitBuf.size < capacityBits) {
            bitBuf.append(if (padToggle) 0x11 else 0xEC, 8)
            padToggle = !padToggle
        }

        val dataCodewords = bitBuf.toByteArray()
        val finalCodewords = interleaveWithEcc(dataCodewords, spec)
        val size = spec.version * 4 + 17
        val isFunction = BooleanArray(size * size)
        val baseModules = BooleanArray(size * size)

        placeFunctionPatterns(size, spec.alignCenters, baseModules, isFunction)
        placeDataBits(size, finalCodewords, baseModules, isFunction)

        // Pick mask (0..7) with lowest penalty score per ISO/IEC 18004
        var bestPenalty = Int.MAX_VALUE
        var bestModules = baseModules
        for (mask in 0..7) {
            val masked = baseModules.copyOf()
            applyMask(size, mask, masked, isFunction)
            drawFormatBits(size, mask, masked)
            val pen = computePenalty(size, masked)
            if (pen < bestPenalty) {
                bestPenalty = pen
                bestModules = masked
            }
        }
        return QrMatrix(size, bestModules)
    }

    private fun interleaveWithEcc(data: ByteArray, spec: VersionSpec): ByteArray {
        val blocks = spec.numBlocks
        val blockDataLen = data.size / blocks
        val dataBlocks = Array(blocks) { b ->
            data.copyOfRange(b * blockDataLen, (b + 1) * blockDataLen)
        }
        val gen = rsGeneratorPoly(spec.ecCodewords)
        val ecBlocks = Array(blocks) { b -> rsRemainder(dataBlocks[b], gen) }
        val out = ByteArray(spec.totalCodewords)
        var pos = 0
        for (i in 0 until blockDataLen) {
            for (b in 0 until blocks) out[pos++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecCodewords) {
            for (b in 0 until blocks) out[pos++] = ecBlocks[b][i]
        }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    private fun rsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val next = IntArray(poly.size + 1)
            val factor = GF_EXP[i]
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], factor)
            }
            poly = next
        }
        return poly
    }

    private fun rsRemainder(data: ByteArray, gen: IntArray): ByteArray {
        val deg = gen.size - 1
        val rem = IntArray(deg)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor rem[0]
            System.arraycopy(rem, 1, rem, 0, deg - 1)
            rem[deg - 1] = 0
            for (i in 0 until deg) {
                rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
            }
        }
        return ByteArray(deg) { rem[it].toByte() }
    }

    private fun placeFunctionPatterns(
        size: Int,
        alignCenters: IntArray,
        modules: BooleanArray,
        isFn: BooleanArray
    ) {
        fun setFn(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                modules[y * size + x] = dark
                isFn[y * size + x] = true
            }
        }

        // Finder patterns + 1-module quiet separator
        val finderOrigins = arrayOf(0 to 0, size - 7 to 0, 0 to size - 7)
        for ((ox, oy) in finderOrigins) {
            for (dy in -1..7) {
                for (dx in -1..7) {
                    val dark = dx in 0..6 && dy in 0..6 && (
                        dx == 0 || dx == 6 || dy == 0 || dy == 6 || (dx in 2..4 && dy in 2..4)
                        )
                    setFn(ox + dx, oy + dy, dark)
                }
            }
        }

        // Timing patterns
        for (i in 8 until size - 8) {
            setFn(i, 6, i % 2 == 0)
            setFn(6, i, i % 2 == 0)
        }

        // Alignment patterns
        for (cy in alignCenters) {
            for (cx in alignCenters) {
                if ((cx <= 8 && cy <= 8) || (cx >= size - 9 && cy <= 8) || (cx <= 8 && cy >= size - 9)) continue
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFn(cx + dx, cy + dy, dist != 1)
                    }
                }
            }
        }

        // Reserve format info areas + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFn(8, i, false)
                setFn(i, 8, false)
            }
        }
        for (i in 0..7) {
            setFn(size - 1 - i, 8, false)
            setFn(8, size - 1 - i, false)
        }
        setFn(8, size - 8, true) // Dark module
    }

    private fun placeDataBits(
        size: Int,
        codewords: ByteArray,
        modules: BooleanArray,
        isFn: BooleanArray
    ) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var upward = true
        var col = size - 1
        while (col >= 1) {
            if (col == 6) col-- // Skip vertical timing column
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val x = col - dx
                    val pos = y * size + x
                    if (!isFn[pos]) {
                        val dark = if (bitIdx < totalBits) {
                            val cw = codewords[bitIdx ushr 3].toInt() and 0xFF
                            ((cw ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[pos] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            col -= 2
        }
    }

    private fun applyMask(size: Int, mask: Int, modules: BooleanArray, isFn: BooleanArray) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val pos = y * size + x
                if (isFn[pos]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> (((x * y) % 2) + ((x * y) % 3)) % 2 == 0
                    else -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
                }
                if (invert) modules[pos] = !modules[pos]
            }
        }
    }

    private fun drawFormatBits(size: Int, mask: Int, modules: BooleanArray) {
        // ECC Level L = 01 (2 bits) + 3-bit mask -> 5-bit data -> BCH(15,5) ^ 0x5412
        val data = (0b01 shl 3) or (mask and 7)
        var rem = data
        repeat(10) { rem = (rem shl 1) xor (((rem ushr 9) and 1) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412

        fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0
        // Around top-left finder
        for (i in 0..5) modules[i * size + 8] = bit(i)
        modules[7 * size + 8] = bit(6)
        modules[8 * size + 8] = bit(7)
        modules[8 * size + 7] = bit(8)
        for (i in 9..14) modules[8 * size + (14 - i)] = bit(i)
        // Secondary copies
        for (i in 0..7) modules[8 * size + (size - 1 - i)] = bit(i)
        for (i in 8..14) modules[(size - 15 + i) * size + 8] = bit(i)
        modules[(size - 8) * size + 8] = true
    }

    private fun computePenalty(size: Int, m: BooleanArray): Int {
        var penalty = 0
        // Rule 1: adjacent runs >= 5
        for (y in 0 until size) {
            var runColor = m[y * size]
            var runLen = 1
            for (x in 1 until size) {
                val c = m[y * size + x]
                if (c == runColor) runLen++ else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c; runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = m[x]
            var runLen = 1
            for (y in 1 until size) {
                val c = m[y * size + x]
                if (c == runColor) runLen++ else {
                    if (runLen >= 5) penalty += 3 + (runLen - 5)
                    runColor = c; runLen = 1
                }
            }
            if (runLen >= 5) penalty += 3 + (runLen - 5)
        }
        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = m[y * size + x]
                if (c == m[y * size + x + 1] && c == m[(y + 1) * size + x] && c == m[(y + 1) * size + x + 1]) {
                    penalty += 3
                }
            }
        }
        // Rule 3 (Low-18/ISO 18004): finder-like 1011101 runs with >= 4 light modules
        // immediately before or after (the finder's 1:1:3:1:1 signature plus its light
        // separator), in rows AND columns: +40 per occurrence.
        penalty += countFinderLikePatterns(size, m) * 40
        // Rule 4 (Low-18/ISO 18004): dark-ratio deviation from 50%.
        val darkCount = m.count { it }
        val total = size * size
        // R3-Low1: ISO specifies k = floor(|dark*20 - total*10| / total), penalty k*10.
        // (dark*20 - total*10) is |darkRatio% - 50%| scaled by total/5, so integer
        // division here is exactly the spec's floor. The previous ceil-1 form diverged
        // at exact 5 %-quantum boundaries (e.g. diff == 2*total -> floor 2, ceil-1 1).
        val darkRatioDiff = kotlin.math.abs(darkCount * 20L - total * 10L)
        val k = darkRatioDiff / total
        penalty += (k * 10L).toInt()
        return penalty
    }

    /**
     * ISO/IEC 18004 mask rule 3 (Low-18): counts `1011101` runs — rows AND columns —
     * with at least 4 light modules immediately before or after them, +40 per occurrence.
     */
    private fun countFinderLikePatterns(size: Int, m: BooleanArray): Int {
        var count = 0
        for (line in 0 until size) {
            // Row `line`
            count += countFinderLikeRuns(size) { x -> m[line * size + x] }
            // Column `line`
            count += countFinderLikeRuns(size) { y -> m[y * size + line] }
        }
        return count
    }

    private fun countFinderLikeRuns(len: Int, at: (Int) -> Boolean): Int {
        var count = 0
        var i = 0
        while (i + 7 <= len) {
            if (at(i) && !at(i + 1) && at(i + 2) && at(i + 3) && at(i + 4) && !at(i + 5) && at(i + 6)) {
                val lightBefore = i >= 4 && !at(i - 4) && !at(i - 3) && !at(i - 2) && !at(i - 1)
                val lightAfter = i + 10 < len && !at(i + 7) && !at(i + 8) && !at(i + 9) && !at(i + 10)
                if (lightBefore) count++
                if (lightAfter) count++
            }
            i++
        }
        return count
    }

    private class BitBuffer {
        private val bytes = ArrayList<Byte>(64)
        var size: Int = 0
            private set

        fun append(value: Int, bitLen: Int) {
            for (i in bitLen - 1 downTo 0) {
                val bit = (value ushr i) and 1
                val byteIdx = size ushr 3
                if (byteIdx >= bytes.size) bytes.add(0)
                if (bit != 0) {
                    bytes[byteIdx] = (bytes[byteIdx].toInt() or (1 shl (7 - (size and 7)))).toByte()
                }
                size++
            }
        }

        fun toByteArray(): ByteArray = ByteArray(bytes.size) { bytes[it] }
    }
}
