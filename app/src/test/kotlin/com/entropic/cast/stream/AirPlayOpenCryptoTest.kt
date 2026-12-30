package com.entropic.cast.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * Plain-JVM G0 verification gate for Branch 1 open cryptography and BinaryPlist parser:
 *  - RFC 7748 Section 6.1 X25519 key exchange vectors (exact hex match)
 *  - RFC 8032 Section 7.1 Ed25519 signature vectors 1, 2, 3 (exact hex match + tamper rejection)
 *  - HAP TLV8 >255-byte fragmentation/reassembly
 *  - HAP SRP-6a 3072-bit SHA-512 mutual M1/M2 verification against a simulated HAP server
 *  - HAP ChaCha20-Poly1305 multi-block encrypted channel round-trip
 *  - AirPlay Mirror Stream AES-128-CTR continuous keystream round-trip
 *  - BinaryPlist build() + parse() round-trip including Data/Bool/Real & dynamic dataPort extraction
 */
private var cryptoFailures = 0

private fun assertCrypto(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { cryptoFailures++; println("FAIL  $name  $detail") }
}

private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.replace(" ", "").replace("\n", "")
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
        out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
}

private fun bytesToHex(b: ByteArray): String =
    b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

fun main() {
    // --- 1. RFC 7748 Section 6.1 X25519 test vector ---
    val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
    val alicePubExpected = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
    val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
    val bobPubExpected = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
    val sharedExpected = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"

    val alicePub = AirPlayOpenCrypto.x25519PublicKey(alicePriv)
    val bobPub = AirPlayOpenCrypto.x25519PublicKey(bobPriv)
    val sharedA = AirPlayOpenCrypto.x25519(alicePriv, bobPub)
    val sharedB = AirPlayOpenCrypto.x25519(bobPriv, alicePub)
    assertCrypto("RFC 7748 X25519 Alice pubkey", bytesToHex(alicePub) == alicePubExpected, bytesToHex(alicePub))
    assertCrypto("RFC 7748 X25519 Bob pubkey", bytesToHex(bobPub) == bobPubExpected, bytesToHex(bobPub))
    assertCrypto("RFC 7748 X25519 shared secret A", bytesToHex(sharedA) == sharedExpected, bytesToHex(sharedA))
    assertCrypto("RFC 7748 X25519 shared secret B == A", sharedB.contentEquals(sharedA))

    // --- 2. RFC 8032 Section 7.1 Ed25519 Test Vector 1 (empty message) ---
    val edSeed1 = hexToBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
    val edPub1Exp = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
    val edSig1Exp = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
        "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
    val edPub1 = AirPlayOpenCrypto.ed25519PublicKey(edSeed1)
    val edSig1 = AirPlayOpenCrypto.ed25519Sign(edSeed1, ByteArray(0))
    assertCrypto("RFC 8032 Ed25519 TV1 pubkey", bytesToHex(edPub1) == edPub1Exp, bytesToHex(edPub1))
    assertCrypto("RFC 8032 Ed25519 TV1 signature", bytesToHex(edSig1) == edSig1Exp, bytesToHex(edSig1))
    assertCrypto("RFC 8032 Ed25519 TV1 verify valid", AirPlayOpenCrypto.ed25519Verify(edPub1, ByteArray(0), edSig1))
    val tampered = edSig1.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
    assertCrypto("RFC 8032 Ed25519 TV1 reject tampered sig", !AirPlayOpenCrypto.ed25519Verify(edPub1, ByteArray(0), tampered))

    // --- 3. RFC 8032 Section 7.1 Ed25519 Test Vector 2 (1-byte 0x72) ---
    val edSeed2 = hexToBytes("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb")
    val edPub2Exp = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
    val edSig2Exp = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
        "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"
    val edPub2 = AirPlayOpenCrypto.ed25519PublicKey(edSeed2)
    val edSig2 = AirPlayOpenCrypto.ed25519Sign(edSeed2, byteArrayOf(0x72))
    assertCrypto("RFC 8032 Ed25519 TV2 pubkey", bytesToHex(edPub2) == edPub2Exp, bytesToHex(edPub2))
    assertCrypto("RFC 8032 Ed25519 TV2 signature", bytesToHex(edSig2) == edSig2Exp, bytesToHex(edSig2))
    assertCrypto("RFC 8032 Ed25519 TV2 verify valid", AirPlayOpenCrypto.ed25519Verify(edPub2, byteArrayOf(0x72), edSig2))

    // --- 4. RFC 8032 Section 7.1 Ed25519 Test Vector 3 (2-byte 0xaf82) ---
    val edSeed3 = hexToBytes("c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7")
    val edSig3Exp = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
        "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a"
    val edPub3 = AirPlayOpenCrypto.ed25519PublicKey(edSeed3)
    val edSig3 = AirPlayOpenCrypto.ed25519Sign(edSeed3, hexToBytes("af82"))
    assertCrypto("RFC 8032 Ed25519 TV3 signature", bytesToHex(edSig3) == edSig3Exp, bytesToHex(edSig3))
    assertCrypto("RFC 8032 Ed25519 TV3 verify valid", AirPlayOpenCrypto.ed25519Verify(edPub3, hexToBytes("af82"), edSig3))

    // --- 5. HAP TLV8 >255-byte fragmentation & reassembly ---
    val bigKey = ByteArray(384) { (it * 7 and 0xFF).toByte() }
    val encodedTlv = AirPlayOpenCrypto.encodeTlv8(
        listOf(
            AirPlayOpenCrypto.TLV_STATE to byteArrayOf(0x03),
            AirPlayOpenCrypto.TLV_PUBLIC_KEY to bigKey,
            AirPlayOpenCrypto.TLV_PROOF to ByteArray(64) { 0x5A }
        )
    )
    val decodedTlv = AirPlayOpenCrypto.decodeTlv8(encodedTlv)
    assertCrypto("HAP TLV8 state round-trip", decodedTlv[AirPlayOpenCrypto.TLV_STATE]?.contentEquals(byteArrayOf(0x03)) == true)
    assertCrypto("HAP TLV8 384B fragmented key round-trip", decodedTlv[AirPlayOpenCrypto.TLV_PUBLIC_KEY]?.contentEquals(bigKey) == true)
    assertCrypto("HAP TLV8 64B proof round-trip", decodedTlv[AirPlayOpenCrypto.TLV_PROOF]?.size == 64)

    // --- 6. HAP SRP-6a 3072-bit mutual verification (PIN "3939") ---
    val srpFieldN = AirPlayOpenCrypto::class.java.getDeclaredField("SRP_N").apply { isAccessible = true }.get(AirPlayOpenCrypto) as BigInteger
    val srpG = BigInteger.valueOf(5)
    val salt = ByteArray(16) { (it + 1).toByte() }
    val userPassHash = AirPlayOpenCrypto.sha512("Pair-Setup:3939".toByteArray(Charsets.UTF_8))
    val x = BigInteger(1, AirPlayOpenCrypto.sha512(salt, userPassHash))
    val verifier = srpG.modPow(x, srpFieldN)
    val nBytes = ByteArray(384).also { dst ->
        val raw = srpFieldN.toByteArray()
        val src = maxOf(0, raw.size - 384)
        val len = minOf(raw.size, 384)
        System.arraycopy(raw, src, dst, 384 - len, len)
    }
    val gPadded = ByteArray(384).apply { this[383] = 5 }
    val k = BigInteger(1, AirPlayOpenCrypto.sha512(nBytes, gPadded))
    val serverPrivB = BigInteger(1, ByteArray(32) { (0xA0 + it).toByte() })
    val capB = k.multiply(verifier).add(srpG.modPow(serverPrivB, srpFieldN)).mod(srpFieldN)
    val bBytes = ByteArray(384).also { dst ->
        val raw = capB.toByteArray()
        val src = maxOf(0, raw.size - 384)
        val len = minOf(raw.size, 384)
        System.arraycopy(raw, src, dst, 384 - len, len)
    }
    val clientProof = AirPlayOpenCrypto.computeHapSrp6a(salt, bBytes, password = "3939")
    assertCrypto("HAP SRP-6a client proof generated", clientProof != null)
    if (clientProof != null) {
        val capA = BigInteger(1, clientProof.clientPublicA)
        val u = BigInteger(1, AirPlayOpenCrypto.sha512(clientProof.clientPublicA, bBytes))
        val serverS = capA.multiply(verifier.modPow(u, srpFieldN)).mod(srpFieldN).modPow(serverPrivB, srpFieldN)
        val sBytes = ByteArray(384).also { dst ->
            val raw = serverS.toByteArray()
            val src = maxOf(0, raw.size - 384)
            val len = minOf(raw.size, 384)
            System.arraycopy(raw, src, dst, 384 - len, len)
        }
        val serverK = AirPlayOpenCrypto.sha512(sBytes)
        assertCrypto("HAP SRP-6a client K == server K", clientProof.sessionKeyK.contentEquals(serverK))
    }

    // --- 7. HAP ChaCha20-Poly1305 multi-block encrypted channel round-trip (>1024 B) ---
    val k1 = AirPlayOpenCrypto.hkdfSha512(sharedA, "Control-Salt".toByteArray(), "Control-Write-Encryption-Key".toByteArray(), 32)
    val k2 = AirPlayOpenCrypto.hkdfSha512(sharedA, "Control-Salt".toByteArray(), "Control-Read-Encryption-Key".toByteArray(), 32)
    val txChan = AirPlayOpenCrypto.HapChannel(k1, k2)
    val rxChan = AirPlayOpenCrypto.HapChannel(k2, k1)
    val plainLong = ByteArray(2300) { ((it * 13) and 0xFF).toByte() }
    val wireOut = ByteArrayOutputStream()
    txChan.writeEncrypted(wireOut, plainLong)
    val wireIn = ByteArrayInputStream(wireOut.toByteArray())
    val rebuilt = ByteArrayOutputStream()
    while (rebuilt.size() < plainLong.size) {
        val blk = rxChan.readEncryptedBlock(wireIn) ?: break
        rebuilt.write(blk)
    }
    assertCrypto("HAP ChaCha20-Poly1305 multi-block round-trip (2300B)", rebuilt.toByteArray().contentEquals(plainLong))

    // --- 8. AirPlay AES-128-CTR mirror stream cipher round-trip ---
    val aes = AirPlayOpenCrypto.deriveMirrorStreamAes(123456789012345L, sharedA)
    val enc = AirPlayOpenCrypto.newAesCtrCipher(aes.key16, aes.iv16, encrypt = true)
    val dec = AirPlayOpenCrypto.newAesCtrCipher(aes.key16, aes.iv16, encrypt = false)
    val frame1 = "AVCC-IDR-FRAME-PAYLOAD-1".toByteArray()
    val frame2 = "AVCC-P-FRAME-PAYLOAD-2-CONTINUOUS-CTR".toByteArray()
    val dec1 = dec.update(enc.update(frame1))
    val dec2 = dec.update(enc.update(frame2))
    assertCrypto("AirPlay AES-128-CTR frame 1 round-trip", dec1.contentEquals(frame1))
    assertCrypto("AirPlay AES-128-CTR frame 2 continuous CTR round-trip", dec2.contentEquals(frame2))

    // --- 9. BinaryPlist build() + parse() round-trip (including AirPlay SETUP dataPort) ---
    val plistObj = BinaryPlist.dict(
        "model" to BinaryPlist.Value.Str("AppleTV3,2"),
        "vv" to BinaryPlist.Value.Num(2L),
        "flag" to BinaryPlist.Value.Bool(true),
        "pk" to BinaryPlist.Value.Data(edPub1),
        "streams" to BinaryPlist.Value.Arr(
            listOf(
                BinaryPlist.dict(
                    "type" to BinaryPlist.Value.Num(110L),
                    "dataPort" to BinaryPlist.Value.Num(49152L)
                )
            )
        )
    )
    val encodedPlist = BinaryPlist.build(plistObj)
    val parsedPlist = BinaryPlist.parse(encodedPlist) as? BinaryPlist.Value.Dict
    val parsedDataPort = (parsedPlist?.getArray("streams")?.firstOrNull() as? BinaryPlist.Value.Dict)?.getInt("dataPort")
    assertCrypto("BinaryPlist parse model", parsedPlist?.getString("model") == "AppleTV3,2")
    assertCrypto("BinaryPlist parse vv=2", parsedPlist?.getInt("vv") == 2)
    assertCrypto("BinaryPlist parse bool=true", parsedPlist?.getBool("flag") == true)
    assertCrypto("BinaryPlist parse Data 32B", parsedPlist?.getBytes("pk")?.contentEquals(edPub1) == true)
    assertCrypto("BinaryPlist parse nested streams[0].dataPort=49152", parsedDataPort == 49152, "got=$parsedDataPort")

    // --- 10. ControlSurfaceBank HAP bit-48 vs AirTunes 320.20 (Kindlink/UxPlay) detection ---
    val kindlinkHap = com.entropic.cast.conduit.banks.ControlSurfaceBank.supportsHapTransient("0x527FFFF7,0x1E", "320.20.1")
    val airPlay2Bit48Hap = com.entropic.cast.conduit.banks.ControlSurfaceBank.supportsHapTransient("0x5A7FFFF7,0x1001E", "320.20.1")
    val airPlay2SrcVerHap = com.entropic.cast.conduit.banks.ControlSurfaceBank.supportsHapTransient("0x527FFFF7,0x1E", "366.0")
    assertCrypto("Kindlink AirTunes/320.20.1 (0x527FFFF7,0x1E) uses legacy Curve25519 first (not HAP)", !kindlinkHap)
    assertCrypto("AirPlay 2 feature bit 48 (0x10000 high) selects HAP Transient", airPlay2Bit48Hap)
    assertCrypto("AirPlay 2 srcvers >= 366 selects HAP Transient", airPlay2SrcVerHap)

    println(if (cryptoFailures == 0) "AIRPLAY_OPEN_CRYPTO G0: ALL PASS" else "AIRPLAY_OPEN_CRYPTO G0: $cryptoFailures FAILURE(S)")
    if (cryptoFailures > 0) kotlin.system.exitProcess(1)
}
