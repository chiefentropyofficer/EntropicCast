package com.entropic.cast.stream

import java.io.ByteArrayOutputStream

/**
 * Minimal binary property list (bplist00) writer - exactly the schema the
 * classic AirPlay mirroring POST /stream body needs: dicts, arrays, strings
 * and 64-bit integers, with sorted dict keys and structural object dedup,
 * the way Apple's own writer emits them (openairplay spec, screen mirroring
 * HTTP requests: "The client sends a binary property list").
 *
 * Format (Cross-Platform Property List, binary variant):
 *  - 8-byte magic "bplist00"
 *  - flattened object table; refs are 1 or 2 bytes depending on object count
 *  - dict keys sorted by key string (Apple's writer sorts)
 *  - offset table (1/2/4/8-byte entries) + 32-byte trailer carrying
 *    offsetSize, objectRefSize, numObjects, topObject, offsetTableOffset
 *
 * No reader lives here: parsing is asserted by the G0 test's own reader,
 * so a fixture regression shows up as a byte-level test failure.
 */
object BinaryPlist {

    /** Property list node: string, integer, array or dict. Structural equality is
     *  what the object-dedup map keys on, so these must be data classes. */
    sealed class Value {
        data class Str(val text: String) : Value()
        data class Num(val value: Long) : Value()
        data class Arr(val items: List<Value>) : Value()
        data class Dict(val entries: List<Pair<String, Value>>) : Value()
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
                is Value.Str, is Value.Num -> {}
            }
            return id
        }
        val top = intern(root)

        // Pass 2: encode every object to bytes (refs resolved via the id map).
        val refSize = if (objects.size < 256) 1 else 2
        val encoded = objects.map { encode(it, ids, refSize) }

        // Pass 3: offset table. Pick the smallest width that can address the
        // offset table itself (payload + numObjects * offsetSize).
        var payload = 8 // "bplist00"
        for (e in encoded) payload += e.size
        var offsetSize = 1
        while (offsetSize < 8 && payload + objects.size * offsetSize >= (1L shl (8 * offsetSize))) offsetSize = offsetSize shl 1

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

    // ------------------------------------------------------------ encoding

    private fun encode(v: Value, ids: HashMap<Value, Int>, refSize: Int): ByteArray {
        val out = ByteArrayOutputStream()
        when (v) {
            is Value.Str -> encodeStr(v.text, out)
            is Value.Num -> encodeNum(v.value, out)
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
            value in 0..Byte.MAX_VALUE -> {
                out.write(0x10); out.write(value.toInt() and 0xFF)
            }
            value in 0..Short.MAX_VALUE -> {
                out.write(0x11); out.write((value shr 8).toInt() and 0xFF); out.write(value.toInt() and 0xFF)
            }
            value in 0..Int.MAX_VALUE -> {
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
        when (refSize) {
            1 -> out.write(ref and 0xFF)
            else -> { out.write((ref shr 8) and 0xFF); out.write(ref and 0xFF) }
        }
    }

    private fun writeBe64(out: ByteArrayOutputStream, v: Long) {
        for (s in 56 downTo 0 step 8) out.write((v shr s).toInt() and 0xFF)
    }
}
