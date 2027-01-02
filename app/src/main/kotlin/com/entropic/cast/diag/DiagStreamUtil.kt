package com.entropic.cast.diag

import java.io.InputStream

internal fun readLimitedUtf8(stream: InputStream, maxChars: Int): String =
    stream.bufferedReader(Charsets.UTF_8).use { reader ->
        val buf = CharArray(minOf(maxChars, 1024).coerceAtLeast(1))
        val sb = StringBuilder(buf.size)
        while (sb.length < maxChars) {
            val n = reader.read(buf, 0, minOf(buf.size, maxChars - sb.length))
            if (n <= 0) break
            sb.append(buf, 0, n)
        }
        sb.toString()
    }
