package com.entropic.cast.ui

/**
 * Low-19 decodability gate: a full READBACK DECODER lives ONLY in this test and proves the
 * [QrMatrixEncoder] output is a genuinely decodable ISO/IEC 18004 symbol — not just
 * structurally similar. For every case:
 *  1. rebuild the isFunction map (finders + separators, timing, alignment, format areas,
 *     dark module) independently from the encoder's placement code;
 *  2. read the format bits, BCH-verify them, decode ECC level + mask, and cross-check the
 *     two format copies;
 *  3. unmask with the decoded mask, zigzag-extract the codewords;
 *  4. de-interleave and verify every Reed-Solomon block's syndromes are zero;
 *  5. verify Byte-mode header (mode + length + terminator + pad codewords) and that the
 *     payload round-trips exactly;
 *  6. assert the chosen version's matrix size at every V1..V6 capacity boundary.
 * Plain-JVM main() runner (repo wall: stdlib only, no test framework dep).
 */
private var qrFailures = 0

private fun assertQ(name: String, cond: Boolean, detail: String = ""): Boolean {
    if (cond) println("PASS  $name")
    else { qrFailures++; println("FAIL  $name  $detail") }
    return cond
}

// This encoder's Version 1..6 Level-L table (total codewords, EC codewords per block,
// block count, alignment centers) — restated here so the decoder does NOT trust the
// encoder's private SPECS but still knows the symbol geometry per version.
private val TOTAL_CODEWORDS = intArrayOf(26, 44, 70, 100, 134, 172)
private val EC_PER_BLOCK = intArrayOf(7, 10, 15, 20, 26, 18)
private val NUM_BLOCKS = intArrayOf(1, 1, 1, 1, 1, 2)
private val ALIGN_CENTERS = arrayOf(
    intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30), intArrayOf(6, 34)
)

// GF(256) with the QR field polynomial x^8 + x^4 + x^3 + x^2 + 1 (0x11D).
private object QrGf {
    val EXP = IntArray(512)
    val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x
            LOG[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }
}

private fun gfMul(a: Int, b: Int): Int = if (a == 0 || b == 0) 0 else QrGf.EXP[QrGf.LOG[a] + QrGf.LOG[b]]

/** All syndromes S_j = C(alpha^j), j in 0 until ecLen, must vanish for a valid RS codeword. */
private fun rsSyndromesZero(codeword: ByteArray, ecLen: Int): Boolean {
    for (j in 0 until ecLen) {
        var s = 0
        for (b in codeword) {
            s = gfMul(s, QrGf.EXP[j]) xor (b.toInt() and 0xFF)
        }
        if (s != 0) return false
    }
    return true
}

private fun buildFunctionMap(size: Int, version: Int): BooleanArray {
    val isFn = BooleanArray(size * size)
    fun mark(x: Int, y: Int) {
        if (x in 0 until size && y in 0 until size) isFn[y * size + x] = true
    }
    // Finder patterns + 1-module separators
    val origins = arrayOf(0 to 0, size - 7 to 0, 0 to size - 7)
    for ((ox, oy) in origins) {
        for (dy in -1..7) {
            for (dx in -1..7) mark(ox + dx, oy + dy)
        }
    }
    // Timing patterns
    for (i in 8 until size - 8) {
        mark(i, 6)
        mark(6, i)
    }
    // Alignment patterns (skipping the finder corners, as the encoder does)
    val centers = ALIGN_CENTERS[version - 1]
    for (cy in centers) {
        for (cx in centers) {
            if ((cx <= 8 && cy <= 8) || (cx >= size - 9 && cy <= 8) || (cx <= 8 && cy >= size - 9)) continue
            for (dy in -2..2) {
                for (dx in -2..2) mark(cx + dx, cy + dy)
            }
        }
    }
    // Format info reservations + dark module
    for (i in 0..8) {
        if (i != 6) {
            mark(8, i)
            mark(i, 8)
        }
    }
    for (i in 0..7) {
        mark(size - 1 - i, 8)
        mark(8, size - 1 - i)
    }
    mark(8, size - 8)
    return isFn
}

/** Reads the 15 format bits from either copy; returns bits 0..14 packed LSB-indexed. */
private fun readFormatBits(m: BooleanArray, size: Int, secondary: Boolean): Int {
    var bits = 0
    if (!secondary) {
        for (i in 0..5) if (m[i * size + 8]) bits = bits or (1 shl i)
        if (m[7 * size + 8]) bits = bits or (1 shl 6)
        if (m[8 * size + 8]) bits = bits or (1 shl 7)
        if (m[8 * size + 7]) bits = bits or (1 shl 8)
        for (i in 9..14) if (m[8 * size + (14 - i)]) bits = bits or (1 shl i)
    } else {
        for (i in 0..7) if (m[8 * size + (size - 1 - i)]) bits = bits or (1 shl i)
        for (i in 8..14) if (m[(size - 15 + i) * size + 8]) bits = bits or (1 shl i)
    }
    return bits
}

private fun maskBit(mask: Int, x: Int, y: Int): Boolean = when (mask) {
    0 -> (x + y) % 2 == 0
    1 -> y % 2 == 0
    2 -> x % 3 == 0
    3 -> (x + y) % 3 == 0
    4 -> ((y / 2) + (x / 3)) % 2 == 0
    5 -> (x * y) % 2 + (x * y) % 3 == 0
    6 -> (((x * y) % 2) + ((x * y) % 3)) % 2 == 0
    else -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
}

/**
 * Full readback decode: returns null on the first failed stage (with the reason logged by
 * the caller via the case name), or the decoded payload String on success.
 */
private fun decodeQr(matrix: QrMatrixEncoder.QrMatrix, caseName: String): String? {
    val size = matrix.size
    val version = (size - 17) / 4
    if (version !in 1..6 || size != version * 4 + 17) {
        assertQ("$caseName: matrix is a valid V1..V6 square", false, "size=$size")
        return null
    }
    val m = matrix.modules

    // 1. Rebuild the function-module map.
    val isFn = buildFunctionMap(size, version)

    // 2. Format bits: BCH-verify, decode ECC level + mask, cross-check both copies.
    val bitsPrimary = readFormatBits(m, size, secondary = false)
    val bitsSecondary = readFormatBits(m, size, secondary = true)
    if (!assertQ("$caseName: both format copies agree", bitsPrimary == bitsSecondary, "p=$bitsPrimary s=$bitsSecondary")) return null
    val unmasked = bitsPrimary xor 0x5412
    val data5 = (unmasked shr 10) and 0x1F
    var rem = data5
    repeat(10) { rem = (rem shl 1) xor (((rem shr 9) and 1) * 0x537) }
    if (!assertQ("$caseName: format info BCH-verifies", ((data5 shl 10) or (rem and 0x3FF)) == unmasked, "data=$data5")) return null
    val eccLevel = (data5 shr 3) and 0x3
    val mask = data5 and 0x7
    if (!assertQ("$caseName: format decodes ECC level L (01)", eccLevel == 0b01, "ecc=$eccLevel")) return null

    // 3. Unmask data modules.
    val data = BooleanArray(size * size)
    for (y in 0 until size) {
        for (x in 0 until size) {
            val pos = y * size + x
            data[pos] = if (isFn[pos]) m[pos] else (m[pos] xor maskBit(mask, x, y))
        }
    }

    // 4. Zigzag-extract the codeword bits (skip the timing column, alternate direction).
    val totalCodewords = TOTAL_CODEWORDS[version - 1]
    val codewords = ByteArray(totalCodewords)
    var bitIdx = 0
    var upward = true
    var col = size - 1
    while (col >= 1 && bitIdx < totalCodewords * 8) {
        if (col == 6) col--
        for (step in 0 until size) {
            val y = if (upward) size - 1 - step else step
            for (dx in 0..1) {
                val x = col - dx
                if (!isFn[y * size + x]) {
                    if (bitIdx < totalCodewords * 8 && data[y * size + x]) {
                        codewords[bitIdx shr 3] = (codewords[bitIdx shr 3].toInt() or (1 shl (7 - (bitIdx and 7)))).toByte()
                    }
                    bitIdx++
                }
            }
        }
        upward = !upward
        col -= 2
    }
    if (!assertQ("$caseName: zigzag reached every data module", bitIdx >= totalCodewords * 8, "bitIdx=$bitIdx need=${totalCodewords * 8}")) return null

    // 5. De-interleave into RS blocks; verify syndromes == 0 per block.
    val blocks = NUM_BLOCKS[version - 1]
    val ecLen = EC_PER_BLOCK[version - 1]
    val dataCapacity = totalCodewords - ecLen * blocks
    val blockDataLen = dataCapacity / blocks
    val dataCodewords = ByteArray(dataCapacity)
    for (i in 0 until blockDataLen) {
        for (b in 0 until blocks) dataCodewords[b * blockDataLen + i] = codewords[i * blocks + b]
    }
    val ecOffset = blockDataLen * blocks
    for (b in 0 until blocks) {
        val block = ByteArray(blockDataLen + ecLen)
        System.arraycopy(dataCodewords, b * blockDataLen, block, 0, blockDataLen)
        for (i in 0 until ecLen) block[blockDataLen + i] = codewords[ecOffset + i * blocks + b]
        if (!assertQ("$caseName: RS block $b syndromes are zero", rsSyndromesZero(block, ecLen))) return null
    }

    // 6. Byte-mode bit stream: mode + length + payload + terminator + pad codewords.
    fun bit(at: Int): Int = (dataCodewords[at shr 3].toInt() ushr (7 - (at and 7))) and 1
    val mode = bit(0) shl 3 or (bit(1) shl 2) or (bit(2) shl 1) or bit(3)
    if (!assertQ("$caseName: mode nibble is Byte mode (0100)", mode == 0b0100, "mode=$mode")) return null
    var len = 0
    for (i in 0 until 8) len = (len shl 1) or bit(4 + i)
    val payload = ByteArray(len)
    for (i in 0 until len) {
        var b = 0
        for (j in 0 until 8) b = (b shl 1) or bit(12 + i * 8 + j)
        payload[i] = b.toByte()
    }
    val usedBits = 12 + len * 8
    val capacityBits = dataCapacity * 8
    val termBits = minOf(4, capacityBits - usedBits)
    var terminatorOk = usedBits + termBits <= capacityBits
    for (i in 0 until termBits) if (bit(usedBits + i) != 0) terminatorOk = false
    if (!assertQ("$caseName: terminator bits are zero", terminatorOk)) return null
    var padOk = true
    for (i in usedBits + termBits until ((usedBits + termBits + 7) / 8) * 8) if (bit(i) != 0) padOk = false
    var expectPad = 0xEC
    for (i in (usedBits + termBits + 7) / 8 until dataCapacity) {
        if ((dataCodewords[i].toInt() and 0xFF) != expectPad) padOk = false
        expectPad = if (expectPad == 0xEC) 0x11 else 0xEC
    }
    if (!assertQ("$caseName: pad codewords alternate EC/11 after byte-boundary zeros", padOk)) return null

    return String(payload, Charsets.UTF_8)
}

private fun urlOf(len: Int): String =
    ("http://192.0.2.10:8088/direct#" + "0123456789".repeat(24)).take(len)

fun main() {
    // V1..V6 byte-mode capacity boundaries for THIS encoder (data codewords minus 2 bytes
    // of mode+length overhead): 17 / 32 / 53 / 78 / 106 / 134 payload bytes.
    val boundaries = listOf(
        17 to 21, 18 to 25,
        32 to 25, 33 to 29,
        53 to 29, 54 to 33,
        78 to 33, 79 to 37,
        106 to 37, 107 to 41,
        134 to 41
    )
    for ((len, expectedSize) in boundaries) {
        val url = urlOf(len)
        val matrix = QrMatrixEncoder.encode(url)
        if (!assertQ("V-boundary len=$len: encodes", matrix != null)) continue
        assertQ("V-boundary len=$len: chosen version size is $expectedSize", matrix!!.size == expectedSize, "size=${matrix.size}")
        val decoded = decodeQr(matrix, "V-boundary len=$len")
        assertQ("V-boundary len=$len: payload round-trips", decoded == url, "decoded=$decoded")
    }

    // Mid-capacity payloads (exercise the EC/11 pad codewords).
    for (len in listOf(10, 40, 100)) {
        val url = urlOf(len)
        val matrix = QrMatrixEncoder.encode(url)
        if (!assertQ("len=$len: encodes", matrix != null)) continue
        val decoded = decodeQr(matrix!!, "len=$len")
        assertQ("len=$len: payload round-trips", decoded == url, "decoded=$decoded")
    }

    assertQ("beyond V6 capacity (135 bytes) returns null", QrMatrixEncoder.encode(urlOf(135)) == null)

    println(if (qrFailures == 0) "QR_DECODABILITY G0: ALL PASS" else "QR_DECODABILITY G0: $qrFailures FAILURE(S)")
    if (qrFailures > 0) kotlin.system.exitProcess(1)
}
