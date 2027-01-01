package com.entropic.cast.stream

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin open cryptography for AirPlay Dynamic / HAP pairing & stream encryption
 * (zero external libraries, works identically on Android API 30-36 and plain JVM tests):
 *  - RFC 7748 X25519 Diffie-Hellman key exchange
 *  - RFC 8032 Ed25519 digital signatures & verification
 *  - RFC 5869 HKDF-SHA512 key derivation
 *  - RFC 5054 3072-bit SRP-6a (SHA-512) for AirPlay 2 HAP transient PIN ("3939") pairing
 *  - HomeKit/AirPlay 2 TLV8 codec with 255-byte fragmentation/reassembly
 *  - RFC 8439 ChaCha20-Poly1305 AEAD & HAP 1024-byte encrypted socket framing
 *  - AirPlay AES-128-CTR Pair-Verify and Mirror Stream key derivation
 *
 * Lawful open-standards cryptography only: generates our own ephemeral keys; never
 * extracts, replays, or bypasses proprietary FairPlay DRM keys.
 */
object AirPlayOpenCrypto {

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val P_MINUS_2: BigInteger = P.subtract(BigInteger.TWO)
    private val P_PLUS_3_DIV_8: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)
    private val A24: BigInteger = BigInteger.valueOf(121665)

    // Ed25519 twisted Edwards constants: -x^2 + y^2 = 1 + d*x^2*y^2 (mod P)
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val D2: BigInteger = D.shiftLeft(1).mod(P)
    private val SQRT_M1: BigInteger = BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val BASE_Y: BigInteger = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
    private val BASE_X: BigInteger = recoverEdX(BASE_Y, signBit = 0)!!
    private val BASE_POINT = EdPoint(BASE_X, BASE_Y, BigInteger.ONE, BASE_X.multiply(BASE_Y).mod(P))
    private val IDENTITY = EdPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    // RFC 5054 3072-bit SRP-6a safe prime N (Group 15) and generator g = 5 (HAP spec)
    private val SRP_N: BigInteger = BigInteger(
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E08" +
            "8A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B" +
            "302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9" +
            "A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE6" +
            "49286651ECE45B3DC2007CB8A163BF0598DA48361C55D39A69163FA8" +
            "FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D" +
            "670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C" +
            "180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
            "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D" +
            "04507A33A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7D" +
            "B3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D226" +
            "1AD2EE6BF12FFA06D98A0864D87602733EC86A64521F2B18177B200C" +
            "BBE117577A615D6C770988C0BAD946E208E24FA074E5AB3143DB5BFC" +
            "E0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF",
        16
    )
    private val SRP_G: BigInteger = BigInteger.valueOf(5)
    private const val SRP_LEN_BYTES = 384

    private val random = SecureRandom()

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (p in parts) md.update(p)
        return md.digest()
    }

    // ------------------------------------------------------------ RFC 7748 X25519

    fun x25519PublicKey(privateKey32: ByteArray): ByteArray {
        val base = ByteArray(32).apply { this[0] = 9 }
        return x25519(privateKey32, base)
    }

    fun x25519(scalar32: ByteArray, uCoord32: ByteArray): ByteArray {
        require(scalar32.size == 32 && uCoord32.size == 32) { "X25519 inputs must be 32 bytes" }
        val kBytes = scalar32.copyOf()
        kBytes[0] = (kBytes[0].toInt() and 248).toByte()
        kBytes[31] = ((kBytes[31].toInt() and 127) or 64).toByte()

        val uBytes = uCoord32.copyOf()
        uBytes[31] = (uBytes[31].toInt() and 127).toByte()
        val x1 = fromLittleEndian(uBytes).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = (kBytes[t ushr 3].toInt() ushr (t and 7)) and 1
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)
            val daPlusCb = da.add(cb).mod(P)
            val daMinusCb = da.subtract(cb).mod(P)
            x3 = daPlusCb.multiply(daPlusCb).mod(P)
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P)
        }
        if (swap != 0) {
            x2 = x3
            z2 = z3
        }
        val res = x2.multiply(z2.modPow(P_MINUS_2, P)).mod(P)
        // RFC 7748 section 6.1: abort when the shared secret is all zero (a
        // small-order/low-order peer point). Callers treat this as a negotiation
        // failure and never derive keys from the result (L-14). Public-key
        // derivation (base point 9) can never produce zero, so this only fires
        // for hostile or corrupted peer keys. RFC test vectors never hit it.
        if (res == BigInteger.ZERO) throw IllegalStateException("X25519 all-zero shared secret")
        return toLittleEndian32(res)
    }

    // ------------------------------------------------------------ RFC 8032 Ed25519

    private data class EdPoint(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    fun ed25519PublicKey(seed32: ByteArray): ByteArray {
        require(seed32.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed32)
        val a = clampEdScalar(h)
        return encodeEdPoint(edScalarMul(BASE_POINT, a))
    }

    fun ed25519Sign(seed32: ByteArray, message: ByteArray): ByteArray {
        require(seed32.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed32)
        val a = clampEdScalar(h)
        val prefix = h.copyOfRange(32, 64)
        val pubA = encodeEdPoint(edScalarMul(BASE_POINT, a))

        val r = fromLittleEndian(sha512(prefix, message)).mod(L)
        val capR = encodeEdPoint(edScalarMul(BASE_POINT, r))
        val k = fromLittleEndian(sha512(capR, pubA, message)).mod(L)
        val s = r.add(k.multiply(a)).mod(L)

        val sig = ByteArray(64)
        System.arraycopy(capR, 0, sig, 0, 32)
        System.arraycopy(toLittleEndian32(s), 0, sig, 32, 32)
        return sig
    }

    fun ed25519Verify(publicKey32: ByteArray, message: ByteArray, signature64: ByteArray): Boolean {
        if (publicKey32.size != 32 || signature64.size != 64) return false
        val pointA = decodeEdPoint(publicKey32) ?: return false
        val capRBytes = signature64.copyOfRange(0, 32)
        val pointR = decodeEdPoint(capRBytes) ?: return false
        val s = fromLittleEndian(signature64.copyOfRange(32, 64))
        if (s >= L) return false

        val k = fromLittleEndian(sha512(capRBytes, publicKey32, message)).mod(L)
        val lhs = edScalarMul(BASE_POINT, s)
        val rhs = edAdd(pointR, edScalarMul(pointA, k))
        return edPointsEqual(lhs, rhs)
    }

    private fun clampEdScalar(h64: ByteArray): BigInteger {
        val clamped = h64.copyOfRange(0, 32)
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 63) or 64).toByte()
        return fromLittleEndian(clamped)
    }

    private fun edAdd(p1: EdPoint, p2: EdPoint): EdPoint {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = p1.t.multiply(D2).multiply(p2.t).mod(P)
        val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return EdPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P)
        )
    }

    private fun edScalarMul(point: EdPoint, scalar: BigInteger): EdPoint {
        var acc = IDENTITY
        var addend = point
        val bits = scalar.bitLength()
        for (i in 0 until bits) {
            if (scalar.testBit(i)) acc = edAdd(acc, addend)
            addend = edAdd(addend, addend)
        }
        return acc
    }

    private fun edPointsEqual(a: EdPoint, b: EdPoint): Boolean {
        val xEq = a.x.multiply(b.z).subtract(b.x.multiply(a.z)).mod(P) == BigInteger.ZERO
        val yEq = a.y.multiply(b.z).subtract(b.y.multiply(a.z)).mod(P) == BigInteger.ZERO
        return xEq && yEq
    }

    private fun encodeEdPoint(pt: EdPoint): ByteArray {
        val zInv = pt.z.modInverse(P)
        val x = pt.x.multiply(zInv).mod(P)
        val y = pt.y.multiply(zInv).mod(P)
        val out = toLittleEndian32(y)
        if (x.testBit(0)) out[31] = (out[31].toInt() or 0x80).toByte()
        return out
    }

    private fun decodeEdPoint(bytes32: ByteArray): EdPoint? {
        if (bytes32.size != 32) return null
        val signBit = (bytes32[31].toInt() ushr 7) and 1
        val yCopy = bytes32.copyOf()
        yCopy[31] = (yCopy[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(yCopy)
        if (y >= P) return null
        val x = recoverEdX(y, signBit) ?: return null
        return EdPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun recoverEdX(y: BigInteger, signBit: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val vInv = v.modInverse(P)
        val x2 = u.multiply(vInv).mod(P)
        if (x2 == BigInteger.ZERO) {
            return if (signBit == 1) null else BigInteger.ZERO
        }
        var x = x2.modPow(P_PLUS_3_DIV_8, P)
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) {
            x = x.multiply(SQRT_M1).mod(P)
        }
        if (x.multiply(x).subtract(x2).mod(P) != BigInteger.ZERO) return null
        if ((if (x.testBit(0)) 1 else 0) != signBit) {
            x = P.subtract(x).mod(P)
        }
        return x
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size + 1)
        for (i in bytes.indices) be[bytes.size - i] = bytes[i]
        return BigInteger(be)
    }

    private fun toLittleEndian32(v: BigInteger): ByteArray {
        val be = v.toByteArray()
        val out = ByteArray(32)
        var dst = 0
        var src = be.size - 1
        while (src >= 0 && dst < 32) {
            out[dst++] = be[src--]
        }
        return out
    }

    // ------------------------------------------------------------ HKDF-SHA512 & AEAD

    fun hkdfSha512(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha512(if (salt.isEmpty()) ByteArray(64) else salt, ikm)
        val out = ByteArrayOutputStream(length)
        var prev = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            val mac = Mac.getInstance("HmacSHA512")
            mac.init(SecretKeySpec(prk, "HmacSHA512"))
            mac.update(prev)
            mac.update(info)
            mac.update(counter.toByte())
            prev = mac.doFinal()
            val take = minOf(prev.size, length - out.size())
            out.write(prev, 0, take)
            counter++
        }
        return out.toByteArray()
    }

    private fun hmacSha512(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(key, "HmacSHA512"))
        return mac.doFinal(data)
    }

    /** HAP 12-byte nonce = 4 zero bytes + 8-byte ASCII/counter nonce. */
    fun hapNonce12(nonce8: ByteArray): ByteArray {
        require(nonce8.size == 8) { "HAP nonce suffix must be 8 bytes" }
        return ByteArray(12).also { System.arraycopy(nonce8, 0, it, 4, 8) }
    }

    fun hapCounterNonce12(counter: Long): ByteArray {
        val out = ByteArray(12)
        for (i in 0 until 8) out[4 + i] = ((counter ushr (8 * i)) and 0xFFL).toByte()
        return out
    }

    fun chacha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    fun chacha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextWithTag: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray? = runCatching {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        cipher.doFinal(ciphertextWithTag)
    }.getOrNull()

    // ------------------------------------------------------------ AirPlay Key Derivation

    data class AesKeyIv(val key16: ByteArray, val iv16: ByteArray)

    fun derivePairVerifyAes(sharedSecret32: ByteArray): AesKeyIv {
        val key = sha512("Pair-Verify-AES-Key".toByteArray(Charsets.US_ASCII), sharedSecret32).copyOf(16)
        val iv = sha512("Pair-Verify-AES-IV".toByteArray(Charsets.US_ASCII), sharedSecret32).copyOf(16)
        return AesKeyIv(key, iv)
    }

    /**
     * Derives the AES-128-CTR mirror stream key & IV from the SETUP-negotiated 16-byte
     * session key and the unsigned 64-bit streamConnectionID — the receiver-side scheme
     * (UxPlay mirror_buffer.c `mirror_buffer_init_aes`, verified against working
     * reference senders):
     *     key = SHA512("AirPlayStreamKey" + id ‖ sessionKey16)[:16]
     *     iv  = SHA512("AirPlayStreamIV"  + id ‖ sessionKey16)[:16]
     * R6 (H-5): the secret input is the SESSION key the receiver derives from its ekey
     * transport (for this app's open lane: 16 zero bytes, or SHA512(zeros ‖ pair-verify
     * ECDH shared)[:16] when pair-verify ran) — never the SRP-6a session key K the old
     * implementation used (no receiver derives the video key from SRP K).
     */
    fun deriveMirrorStreamAes(streamConnectionIdUnsigned: Long, sessionKey16: ByteArray): AesKeyIv {
        val idDecimal = java.lang.Long.toUnsignedString(streamConnectionIdUnsigned)
        val key = sha512("AirPlayStreamKey$idDecimal".toByteArray(Charsets.US_ASCII), sessionKey16).copyOf(16)
        val iv = sha512("AirPlayStreamIV$idDecimal".toByteArray(Charsets.US_ASCII), sessionKey16).copyOf(16)
        return AesKeyIv(key, iv)
    }

    fun newAesCtrCipher(key16: ByteArray, iv16: ByteArray, encrypt: Boolean = true): Cipher {
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key16, "AES"),
            IvParameterSpec(iv16)
        )
        return cipher
    }

    // ------------------------------------------------------------ HAP TLV8 Codec

    const val TLV_METHOD = 0x00
    const val TLV_IDENTIFIER = 0x01
    const val TLV_SALT = 0x02
    const val TLV_PUBLIC_KEY = 0x03
    const val TLV_PROOF = 0x04
    const val TLV_ENCRYPTED_DATA = 0x05
    const val TLV_STATE = 0x06
    const val TLV_ERROR = 0x07
    const val TLV_FLAGS = 0x13

    fun encodeTlv8(items: List<Pair<Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            val t = tag and 0xFF
            if (value.isEmpty()) {
                out.write(t)
                out.write(0)
                continue
            }
            var off = 0
            while (off < value.size) {
                val chunk = minOf(255, value.size - off)
                out.write(t)
                out.write(chunk)
                out.write(value, off, chunk)
                off += chunk
            }
        }
        return out.toByteArray()
    }

    fun decodeTlv8(bytes: ByteArray): Map<Int, ByteArray> {
        val acc = LinkedHashMap<Int, ByteArrayOutputStream>()
        var i = 0
        while (i + 1 < bytes.size) {
            val tag = bytes[i].toInt() and 0xFF
            val len = bytes[i + 1].toInt() and 0xFF
            i += 2
            if (i + len > bytes.size) break
            val buf = acc.getOrPut(tag) { ByteArrayOutputStream() }
            buf.write(bytes, i, len)
            i += len
        }
        return acc.mapValues { it.value.toByteArray() }
    }

    // ------------------------------------------------------------ HAP SRP-6a (3072-bit SHA-512)

    data class SrpClientProof(
        val clientPublicA: ByteArray,
        val proofM1: ByteArray,
        val expectedServerM2: ByteArray,
        val sessionKeyK: ByteArray
    )

    /**
     * Computes HAP SRP-6a client public key A, proof M1, expected server proof M2, and
     * 64-byte session key K using RFC 5054 3072-bit Group 15 + SHA-512 (transient PIN "3939").
     */
    fun computeHapSrp6a(
        salt: ByteArray,
        serverPublicBBytes: ByteArray,
        password: String = "3939",
        username: String = "Pair-Setup",
        clientPrivateOverride: BigInteger? = null
    ): SrpClientProof? {
        val capB = BigInteger(1, serverPublicBBytes)
        if (capB.mod(SRP_N) == BigInteger.ZERO) return null

        val a = clientPrivateOverride ?: BigInteger(1, randomBytes(32))
        val capA = SRP_G.modPow(a, SRP_N)
        val aBytes = toUnsignedBe(capA, SRP_LEN_BYTES)
        val bBytes = toUnsignedBe(capB, SRP_LEN_BYTES)
        val nBytes = toUnsignedBe(SRP_N, SRP_LEN_BYTES)
        val gPadded = toUnsignedBe(SRP_G, SRP_LEN_BYTES)

        val k = BigInteger(1, sha512(nBytes, gPadded))
        val u = BigInteger(1, sha512(aBytes, bBytes))
        if (u == BigInteger.ZERO) return null

        val userPassHash = sha512("$username:$password".toByteArray(Charsets.UTF_8))
        val x = BigInteger(1, sha512(salt, userPassHash))
        val gx = SRP_G.modPow(x, SRP_N)
        val base = capB.subtract(k.multiply(gx).mod(SRP_N)).mod(SRP_N)
        val exp = a.add(u.multiply(x))
        val capS = base.modPow(exp, SRP_N)
        val sBytes = toUnsignedBe(capS, SRP_LEN_BYTES)
        val sessionK = sha512(sBytes)

        val hN = sha512(nBytes)
        val hG = sha512(byteArrayOf(5)) // HAP uses minimal big-endian bytes of g (=0x05) for H(g)
        val hNgXor = ByteArray(64) { idx -> (hN[idx].toInt() xor hG[idx].toInt()).toByte() }
        val hUser = sha512(username.toByteArray(Charsets.UTF_8))
        val m1 = sha512(hNgXor, hUser, salt, aBytes, bBytes, sessionK)
        val m2 = sha512(aBytes, m1, sessionK)

        return SrpClientProof(
            clientPublicA = aBytes,
            proofM1 = m1,
            expectedServerM2 = m2,
            sessionKeyK = sessionK
        )
    }

    private fun toUnsignedBe(v: BigInteger, exactLen: Int): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(exactLen)
        val srcStart = if (raw.size > exactLen) raw.size - exactLen else 0
        val copyLen = minOf(raw.size, exactLen)
        val dstStart = exactLen - copyLen
        System.arraycopy(raw, srcStart, out, dstStart, copyLen)
        return out
    }

    // ------------------------------------------------------------ HAP Encrypted Control Framing

    /**
     * HAP 1024-byte ChaCha20-Poly1305 encrypted transport wrapper for AirPlay 2 RTSP control links.
     * Each block = 2-byte LE plaintext length (AAD) || ciphertext || 16-byte Poly1305 tag.
     */
    class HapChannel(
        private val writeKey32: ByteArray,
        private val readKey32: ByteArray
    ) {
        private var writeCounter = 0L
        private var readCounter = 0L

        fun writeEncrypted(out: OutputStream, plaintext: ByteArray) {
            var off = 0
            while (off < plaintext.size) {
                val chunkLen = minOf(1024, plaintext.size - off)
                val aad = byteArrayOf((chunkLen and 0xFF).toByte(), ((chunkLen ushr 8) and 0xFF).toByte())
                val chunk = plaintext.copyOfRange(off, off + chunkLen)
                val ct = chacha20Poly1305Encrypt(writeKey32, hapCounterNonce12(writeCounter++), chunk, aad)
                out.write(aad)
                out.write(ct)
                off += chunkLen
            }
            out.flush()
        }

        fun readEncryptedBlock(input: InputStream): ByteArray? {
            val aad = readExact(input, 2) ?: return null
            val plainLen = (aad[0].toInt() and 0xFF) or ((aad[1].toInt() and 0xFF) shl 8)
            if (plainLen <= 0 || plainLen > 1024) return null
            val ctWithTag = readExact(input, plainLen + 16) ?: return null
            return chacha20Poly1305Decrypt(readKey32, hapCounterNonce12(readCounter++), ctWithTag, aad)
        }

        private fun readExact(input: InputStream, count: Int): ByteArray? {
            val buf = ByteArray(count)
            var off = 0
            while (off < count) {
                val n = input.read(buf, off, count - off)
                if (n < 0) return null
                off += n
            }
            return buf
        }
    }
}
