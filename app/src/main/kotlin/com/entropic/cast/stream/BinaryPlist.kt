package com.entropic.cast.stream

import java.io.ByteArrayOutputStream

/**
 * Minimal binary property list (bplist00) writer + hardened reader - exactly the
 * schema the classic AirPlay mirroring POST /stream body needs: dicts, arrays,
 * strings and 64-bit integers, with sorted dict keys and structural object dedup,
 * the way Apple's own writer emits them (openairplay spec, screen mirroring
 * HTTP requests: "The client sends a binary property list").
 *
 * Format (Cross-Platform Property List, binary variant):
 *  - 8-byte magic "bplist00"
 *  - flattened object table; refs are 1/2/4 bytes depending on object count
 *  - dict keys sorted by key string (Apple's writer sorts)
 *  - offset table (1/2/4/8-byte entries) + 32-byte trailer carrying
 *    offsetSize, objectRefSize, numObjects, topObject, offsetTableOffset
 *
 * parse() is network-load-bearing: it decodes receiver replies on the AirPlay
 * RTSP lane (GET /info, SETUP bodies, POST /stream responses), so it treats every
 * input as hostile - counts multiply in Long before bounds checks (M-4), any
 * single object larger than the whole input is rejected outright, and malformed
 * input always yields null, never an exception or an overflowed allocation.
 */
object BinaryPlist {

    /** Property list node: string, integer, real, bool, data, array or dict. Structural equality is
     *  what the object-dedup map keys on, so these must be data classes. */
    sealed class Value {
        data class Str(val text: String) : Value()
        data class Num(val value: Long) : Value()
        data class Real(val value: Double) : Value()
        data class Bool(val flag: Boolean) : Value()
        data class Data(val bytes: ByteArray) : Value() {
            override fun equals(other: Any?): Boolean = other is Data && bytes.contentEquals(other.bytes)
            override fun hashCode(): Int = bytes.contentHashCode()
        }
        data class Arr(val items: List<Value>) : Value()
        data class Dict(val entries: List<Pair<String, Value>>) : Value() {
            operator fun get(key: String): Value? = entries.firstOrNull { it.first == key }?.second
            fun getString(key: String): String? = (this[key] as? Str)?.text
            fun getLong(key: String): Long? = (this[key] as? Num)?.value
            fun getInt(key: String): Int? = getLong(key)?.toInt()
            fun getBool(key: String): Boolean? = (this[key] as? Bool)?.flag
            fun getBytes(key: String): ByteArray? = (this[key] as? Data)?.bytes
            fun getArray(key: String): List<Value>? = (this[key] as? Arr)?.items
            fun getDict(key: String): Dict? = this[key] as? Dict
        }
    }

    fun dict(vararg entries: Pair<String, Value>): Value.Dict = Value.Dict(entries.toList())

    /** Encodes [root] as a complete bplist00 document. */
    fun build(root: Value): ByteArray {
        // Pass 1: flatten in preorder, deduplicating structurally equal objects
        // (the mirroring schema repeats the "name" key 15 times; Apple dedups too).
        val objects = ArrayList<Value>()
        val ids = HashMap<Value, Int>()
        fun intern(v: Value): Int {
            val known = ids[v]
            if (known != null) return known
            val id = objects.size
            objects.add(v)
            ids[v] = id
            when (v) {
                is Value.Arr -> v.items.forEach { intern(it) }
                is Value.Dict -> {
                    // Keys sorted at encode time; intern the key strings as objects.
                    v.entries.sortedBy { it.first }.forEach { (k, value) ->
                        intern(Value.Str(k))
                        intern(value)
                    }
                }
                is Value.Str, is Value.Num, is Value.Real, is Value.Bool, is Value.Data -> {}
            }
            return id
        }
        val top = intern(root)

        // Pass 2: encode every object to bytes (refs resolved via the id map).
        // Smallest ref width that fits the object table (L-16: 1/2/4 rather than
        // just 1/2; the mirroring schema stays at 1, this only matters past 64K objects).
        // A 4-byte ref spans >4 billion objects, which is unreachable (and parse()
        // only accepts refSize 1/2/4), so there is no 8-byte branch.
        val refSize = when {
            objects.size < 0x100 -> 1
            objects.size < 0x10000 -> 2
            else -> 4
        }
        val encoded = objects.map { encode(it, ids, refSize) }

        // Pass 3: offset table. Pick the smallest width that can address the
        // offset table itself (payload + numObjects * offsetSize).
        var payload = 8 // "bplist00"
        for (e in encoded) payload += e.size
        var offsetSize = 1
        while (offsetSize < 8 && payload.toLong() + objects.size.toLong() * offsetSize >= (1L shl (8 * offsetSize))) offsetSize = offsetSize shl 1

        val out = ByteArrayOutputStream(payload + objects.size * offsetSize + 32)
        out.write("bplist00".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        var cursor = 8
        for (i in encoded.indices) {
            offsets[i] = cursor
            out.write(encoded[i])
            cursor += encoded[i].size
        }
        for (i in offsets.indices) {
            for (s in 8 * (offsetSize - 1) downTo 0 step 8) out.write(((offsets[i].toLong() shr s) and 0xFFL).toInt())
        }
        val offsetTableOffset = cursor
        // Trailer (32 bytes): 5 unused bytes, sortVersion, offsetIntSize,
        // objectRefSize, numObjects, topObject, offsetTableOffset (big-endian).
        out.write(ByteArray(5))
        out.write(0) // sort version
        out.write(offsetSize)
        out.write(refSize)
        writeBe64(out, objects.size.toLong())
        writeBe64(out, top.toLong())
        writeBe64(out, offsetTableOffset.toLong())
        return out.toByteArray()
    }

    /**
     * Safely decodes a bplist00 byte array (returns null on invalid/corrupted
     * input, never throws). Hardened per M-4: counts multiply in Long and are
     * checked against the offset table before any Int arithmetic or allocation,
     * so hostile or truncated network input cannot overflow into allocations.
     */
    fun parse(bytes: ByteArray): Value? {
        if (bytes.size < 40) return null
        val magic = String(bytes, 0, 8, Charsets.US_ASCII)
        if (!magic.startsWith("bplist0")) return null

        val trailerOff = bytes.size - 32
        val offsetSize = bytes[trailerOff + 6].toInt() and 0xFF
        val refSize = bytes[trailerOff + 7].toInt() and 0xFF
        val numObjects = readBeLong(bytes, trailerOff + 8, 8)
        val topObject = readBeLong(bytes, trailerOff + 16, 8)
        val offsetTableOffset = readBeLong(bytes, trailerOff + 24, 8)

        if (offsetSize !in listOf(1, 2, 4, 8) || refSize !in listOf(1, 2, 4)) return null
        if (numObjects <= 0L || numObjects > 10_000L) return null
        if (topObject < 0L || topObject >= numObjects) return null
        if (offsetTableOffset < 8L || offsetTableOffset > trailerOff.toLong() ||
            numObjects * offsetSize > trailerOff.toLong() - offsetTableOffset
        ) return null

        val offsets = IntArray(numObjects.toInt())
        val baseOff = offsetTableOffset.toInt()
        for (i in offsets.indices) {
            val v = readBeLong(bytes, baseOff + i * offsetSize, offsetSize)
            if (v < 8L || v >= offsetTableOffset) return null
            offsets[i] = v.toInt()
        }

        val memo = HashMap<Int, Value>()
        val visiting = HashSet<Int>()
        var totalVisits = 0
        val maxTotalVisits = 100_000

        fun decodeAt(objIdx: Int, depth: Int): Value? {
            if (depth > 32 || objIdx !in offsets.indices) return null
            if (++totalVisits > maxTotalVisits) return null
            memo[objIdx]?.let { return it }
            if (!visiting.add(objIdx)) return null
            var pos = offsets[objIdx]
            if (pos >= offsetTableOffset.toInt()) {
                visiting.remove(objIdx)
                return null
            }
            val marker = bytes[pos++].toInt() and 0xFF
            val hi = marker ushr 4
            val lo = marker and 0x0F

            fun readCount(): Int {
                if (lo < 0x0F) return lo
                if (pos >= offsetTableOffset.toInt()) return -1
                val lenMarker = bytes[pos++].toInt() and 0xFF
                if ((lenMarker ushr 4) != 0x1) return -1
                val nBytes = 1 shl (lenMarker and 0x0F)
                if (nBytes > 8 || pos + nBytes > offsetTableOffset.toInt()) return -1
                val v = readBeLong(bytes, pos, nBytes)
                pos += nBytes
                // Cheap hard cap (M-4): every count consumer takes at least one byte per
                // element, so any single object claiming more elements than the whole
                // input has bytes is corrupt, whatever the site-specific multiplier.
                if (v !in 0L..bytes.size.toLong()) return -1
                return v.toInt()
            }

            val decoded: Value? = try {
                when (hi) {
                0x0 -> when (lo) {
                    0x8 -> Value.Bool(false)
                    0x9 -> Value.Bool(true)
                    else -> Value.Num(0L)
                }
                0x1 -> {
                    val nBytes = 1 shl lo
                    if (nBytes > 16 || pos + nBytes > offsetTableOffset.toInt()) null
                    else {
                        val v = if (nBytes == 16) readBeLong(bytes, pos + 8, 8) else readBeLong(bytes, pos, nBytes)
                        Value.Num(v)
                    }
                }
                0x2 -> {
                    val nBytes = 1 shl lo
                    if (pos + nBytes > offsetTableOffset.toInt()) null
                    else when (nBytes) {
                        4 -> Value.Real(java.lang.Float.intBitsToFloat(readBeLong(bytes, pos, 4).toInt()).toDouble())
                        8 -> Value.Real(java.lang.Double.longBitsToDouble(readBeLong(bytes, pos, 8)))
                        else -> null
                    }
                }
                0x3 -> { // Date (8-byte float64)
                    if (pos + 8 > offsetTableOffset.toInt()) null
                    else Value.Real(java.lang.Double.longBitsToDouble(readBeLong(bytes, pos, 8)))
                }
                0x4 -> {
                    val count = readCount()
                    if (count < 0 || count.toLong() > offsetTableOffset - pos) null
                    else Value.Data(bytes.copyOfRange(pos, pos + count))
                }
                0x5 -> {
                    val count = readCount()
                    if (count < 0 || count.toLong() > offsetTableOffset - pos) null
                    else Value.Str(String(bytes, pos, count, Charsets.US_ASCII))
                }
                0x6 -> {
                    val count = readCount()
                    if (count < 0) null
                    else {
                        val byteLen = count.toLong() * 2L
                        if (byteLen > offsetTableOffset - pos) null
                        else Value.Str(String(bytes, pos, byteLen.toInt(), Charsets.UTF_16BE))
                    }
                }
                0x8 -> { // UID
                    val nBytes = lo + 1
                    if (nBytes > 8 || pos + nBytes > offsetTableOffset.toInt()) null
                    else Value.Num(readBeLong(bytes, pos, nBytes))
                }
                0xA -> {
                    val count = readCount()
                    val refsLen = count.toLong() * refSize
                    if (count < 0 || refsLen > offsetTableOffset - pos) null
                    else {
                        val items = ArrayList<Value>(count)
                        var ok = true
                        for (i in 0 until count) {
                            val ref = readBeLong(bytes, pos + i * refSize, refSize).toInt()
                            val item = decodeAt(ref, depth + 1)
                            if (item == null) { ok = false; break }
                            items += item
                        }
                        if (ok) Value.Arr(items) else null
                    }
                }
                0xD -> {
                    val count = readCount()
                    val refsLen = count.toLong() * refSize
                    if (count < 0 || refsLen * 2L > offsetTableOffset - pos) null
                    else {
                        val entries = ArrayList<Pair<String, Value>>(count)
                        val valBase = pos + refsLen.toInt()
                        var ok = true
                        for (i in 0 until count) {
                            val kRef = readBeLong(bytes, pos + i * refSize, refSize).toInt()
                            val vRef = readBeLong(bytes, valBase + i * refSize, refSize).toInt()
                            val kVal = decodeAt(kRef, depth + 1) as? Value.Str
                            val vVal = if (kVal != null) decodeAt(vRef, depth + 1) else null
                            if (kVal == null || vVal == null) { ok = false; break }
                            entries += kVal.text to vVal
                        }
                        if (ok) Value.Dict(entries) else null
                    }
                }
                else -> null
                }
            } finally {
                visiting.remove(objIdx)
            }
            if (decoded != null) memo[objIdx] = decoded
            return decoded
        }

        return decodeAt(topObject.toInt(), 0)
    }

    // ------------------------------------------------------------ encoding

    private fun encode(v: Value, ids: HashMap<Value, Int>, refSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        when (v) {
            is Value.Str -> encodeStr(v.text, out)
            is Value.Num -> encodeNum(v.value, out)
            is Value.Real -> {
                out.write(0x23)
                writeBe64(out, java.lang.Double.doubleToRawLongBits(v.value))
            }
            is Value.Bool -> out.write(if (v.flag) 0x09 else 0x08)
            is Value.Data -> {
                putCount(out, 0x40, v.bytes.size)
                out.write(v.bytes)
            }
            is Value.Arr -> {
                putCount(out, 0xA0, v.items.size)
                v.items.forEach { putRef(out, ids.getValue(it), refSize) }
            }
            is Value.Dict -> {
                putCount(out, 0xD0, v.entries.size)
                val sorted = v.entries.sortedBy { it.first }
                sorted.forEach { putRef(out, ids.getValue(Value.Str(it.first)), refSize) }
                sorted.forEach { putRef(out, ids.getValue(it.second), refSize) }
            }
        }
        return out.toByteArray()
    }

    private fun encodeStr(text: String, out: ByteArrayOutputStream) {
        if (text.all { it.code < 0x80 }) {
            putCount(out, 0x50, text.length)
            out.write(text.toByteArray(Charsets.US_ASCII))
        } else {
            val utf16 = text.toByteArray(Charsets.UTF_16BE)
            putCount(out, 0x60, utf16.size / 2)
            out.write(utf16)
        }
    }

    private fun encodeNum(value: Long, out: ByteArrayOutputStream) {
        // Binary-plist 1/2/4-byte integers are UNSIGNED in Apple's format (only
        // the 8-byte form is signed), so negative values always take 8 bytes -
        // a 4-byte negative would be read back as a huge positive by plistlib
        // and Apple's own parser alike.
        when {
            value < 0 -> {
                out.write(0x13)
                for (s in 56 downTo 0 step 8) out.write((value shr s).toInt() and 0xFF)
            }
            value in 0..0xFFL -> {
                out.write(0x10); out.write(value.toInt() and 0xFF)
            }
            value in 0..0xFFFFL -> {
                out.write(0x11); out.write((value shr 8).toInt() and 0xFF); out.write(value.toInt() and 0xFF)
            }
            value in 0..0xFFFF_FFFFL -> {
                out.write(0x12)
                for (s in 24 downTo 0 step 8) out.write((value shr s).toInt() and 0xFF)
            }
            else -> {
                out.write(0x13)
                for (s in 56 downTo 0 step 8) out.write((value shr s).toInt() and 0xFF)
            }
        }
    }

    /** Marker with embedded count, or marker 0xF + an int count when count >= 15. */
    private fun putCount(out: ByteArrayOutputStream, kindMarker: Int, count: Int) {
        if (count < 15) {
            out.write(kindMarker or count)
        } else {
            out.write(kindMarker or 0x0F)
            when {
                count in 0..0xFF -> { out.write(0x10); out.write(count) }
                count in 0..0xFFFF -> { out.write(0x11); out.write(count shr 8); out.write(count and 0xFF) }
                else -> { out.write(0x13); writeBe64(out, count.toLong()) }
            }
        }
    }

    private fun putRef(out: ByteArrayOutputStream, ref: Int, refSize: Int) {
        // Big-endian, exactly refSize bytes wide (1/2/4 - see build()'s width pick).
        for (s in 8 * (refSize - 1) downTo 0 step 8) out.write((ref ushr s) and 0xFF)
    }

    private fun writeBe64(out: ByteArrayOutputStream, v: Long) {
        for (s in 56 downTo 0 step 8) out.write((v shr s).toInt() and 0xFF)
    }

    private fun readBeLong(bytes: ByteArray, offset: Int, len: Int): Long {
        var r = 0L
        for (i in 0 until len) {
            r = (r shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return r
    }
}
