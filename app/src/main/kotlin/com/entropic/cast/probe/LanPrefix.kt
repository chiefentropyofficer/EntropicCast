package com.entropic.cast.probe

import java.net.InetAddress

/**
 * Pure IPv4 prefix math for the probe / known-display layer (audit M-20):
 * the old /24-only string-prefix comparisons (`KnownLanDisplayStore.slash24Prefix`,
 * `WifiTargetManager.isSameSlash24`, the /24-gated gateway inference) silently broke on
 * /16 and /8 LANs — "Recent on this Wi-Fi" and the known-host unicast fallback vanished
 * and `gatewayIp` stayed blank.
 *
 * All parsing is strict IPv4-literal (never DNS): malformed inputs return false/empty
 * instead of blocking on a resolver. Invalid or "unknown" prefix lengths (0, negative,
 * >32) conservatively fall back to /24 so legacy behavior is preserved.
 */
object LanPrefix {

    /** Prefix lengths outside 1..32 — including the "unknown" 0/-1 sentinels — fall back to /24. */
    fun effectivePrefixLen(prefixLen: Int): Int = if (prefixLen in 1..32) prefixLen else 24

    /**
     * InetAddress-based mask compare: true when [a] and [b] share the first [prefixLen]
     * bits. Invalid/0 prefix lengths fall back to /24; malformed or non-literal inputs
     * never match. This is the generalized replacement for /24 string-prefix equality.
     */
    fun samePrefix(a: String, b: String, prefixLen: Int): Boolean {
        val len = effectivePrefixLen(prefixLen)
        val ab = ipv4Bytes(a) ?: return false
        val bb = ipv4Bytes(b) ?: return false
        val fullBytes = len / 8
        for (i in 0 until fullBytes) {
            if (ab[i] != bb[i]) return false
        }
        val remBits = len % 8
        if (remBits > 0) {
            val mask = REM_BIT_MASK[remBits]
            if ((ab[fullBytes].toInt() and mask) != (bb[fullBytes].toInt() and mask)) return false
        }
        return true
    }

    /**
     * Generalized gateway inference for any prefix length (audit M-20): the network
     * address of [ip] within [prefixLen], plus one — the conventional router address on
     * the subnet (x.y.z.1 on /24, x.y.0.1 on /16, x.0.0.1 on /8). "" when unparseable.
     */
    fun networkAddressPlusOne(ip: String, prefixLen: Int): String {
        val len = effectivePrefixLen(prefixLen)
        val b = ipv4Bytes(ip) ?: return ""
        val net = ByteArray(4)
        for (i in 0 until 4) {
            val bits = (len - i * 8).coerceIn(0, 8)
            val mask = if (bits == 0) 0 else (0xFF shl (8 - bits)) and 0xFF
            net[i] = ((b[i].toInt() and 0xFF) and mask).toByte()
        }
        // +1 within the subnet with full carry (R3-Low6: the old `net[3] + 1` wrapped
        // x.y.z.255 -> x.y.z.0 on /32-ish prefixes instead of carrying into octet 3;
        // the /24 case reproduces the legacy inferSubnetDotOne exactly either way).
        var carry = 1
        for (i in 3 downTo 0) {
            if (carry == 0) break
            val v = (net[i].toInt() and 0xFF) + carry
            net[i] = (v and 0xFF).toByte()
            carry = v shr 8
        }
        return runCatching { InetAddress.getByAddress(net).hostAddress.orEmpty() }.getOrDefault("")
    }

    /**
     * RFC 6598 carrier-grade NAT range 100.64.0.0/10 (which includes Tailscale-style
     * 100.100.* overlays). Meaningful ONLY for the PHONE's own link addresses — never
     * for a TV's IP found in log text (audit M-14: a TV legitimately inside
     * 100.64.0.0/10 must not false-positive). R4-1: on the phone this is a CORROBORATING
     * VPN signal at most (VpnHeuristics), never a sufficient one — consumer CPE
     * (Starlink bypass, 5G-home IP-passthrough) assigns this range to ordinary LANs
     * with no VPN anywhere, and a Tailscale overlay renumbers the tun interface while
     * the Wi-Fi link stays 192.168.x (which this link check misses entirely).
     */
    fun isCgnat(ip: String): Boolean {
        val b = ipv4Bytes(ip) ?: return false
        return (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xFF) in 64..127
    }

    /** Strict IPv4 literal parse (no DNS): the 4 address bytes, or null when malformed. */
    fun ipv4Bytes(ip: String): ByteArray? {
        val s = ip.trim()
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.any { it !in '0'..'9' }) return null
            // reject leading zeros: "010" is octal-ambiguous in some parsers
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** High-bit mask for the trailing partial byte of a non-byte-aligned prefix (index = remaining bits 1..7). */
    private val REM_BIT_MASK = intArrayOf(
        0x00, 0x80, 0xC0, 0xE0, 0xF0, 0xF8, 0xFC, 0xFE
    )
}
