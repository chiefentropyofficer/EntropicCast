package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit M-12 (router-IP guard keyed on link KIND, not hasInternet)
 * and audit M-20 (generalized IPv4 prefix matching for /16 and /8 LANs, including the
 * cross-/24 matches the old string-prefix code missed, the generalized gateway
 * inference, and the backward-compatible persisted /24 store-key matching).
 */
private var rgpFailures = 0

private fun assertRgp(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { rgpFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    // ---- M-12: RouterGuardPolicy -----------------------------------------------------------
    // Infrastructure links ALWAYS exclude the gateway, regardless of internet validation:
    // an ISP outage (hasInternet=false) must not re-enable router-IP poisoning.
    assertRgp(
        "Infra WLAN with validated internet excludes the gateway",
        RouterGuardPolicy.excludeGatewayIp(isSoftAp = false, gatewayIp = "192.168.0.1") == "192.168.0.1"
    )
    assertRgp(
        "Infra WLAN during ISP outage (unvalidated) STILL excludes the gateway",
        RouterGuardPolicy.excludeGatewayIp(isSoftAp = false, gatewayIp = "192.168.0.1") == "192.168.0.1"
    )
    assertRgp(
        "SoftAP dongle link KEEPS the gateway (the gateway IS the dongle)",
        RouterGuardPolicy.excludeGatewayIp(isSoftAp = true, gatewayIp = "192.168.49.1").isEmpty()
    )
    assertRgp(
        "Blank or absent gateway excludes nothing on either link kind",
        RouterGuardPolicy.excludeGatewayIp(isSoftAp = false, gatewayIp = "").isEmpty() &&
            RouterGuardPolicy.excludeGatewayIp(isSoftAp = false, gatewayIp = null).isEmpty() &&
            RouterGuardPolicy.excludeGatewayIp(isSoftAp = true, gatewayIp = null).isEmpty()
    )

    // ---- M-20: samePrefix (/24, /16, /8, bit boundaries, fallbacks) ------------------------
    assertRgp("samePrefix /24 matches inside one /24", LanPrefix.samePrefix("192.168.1.10", "192.168.1.200", 24))
    assertRgp("samePrefix /24 rejects different /24s", !LanPrefix.samePrefix("192.168.1.10", "192.168.2.10", 24))
    assertRgp(
        "samePrefix /16 matches ACROSS /24s (the old string-prefix compare missed this)",
        LanPrefix.samePrefix("192.168.50.7", "192.168.10.5", 16)
    )
    assertRgp("samePrefix /16 rejects different /16s", !LanPrefix.samePrefix("192.168.50.7", "192.169.10.5", 16))
    assertRgp("samePrefix /8 matches across /16s", LanPrefix.samePrefix("10.1.2.3", "10.200.3.4", 8))
    assertRgp("samePrefix /8 rejects different /8s", !LanPrefix.samePrefix("10.1.2.3", "11.1.2.3", 8))
    assertRgp(
        "samePrefix honors non-byte-aligned /25 boundary",
        !LanPrefix.samePrefix("10.0.0.0", "10.0.0.255", 25) && LanPrefix.samePrefix("10.0.0.5", "10.0.0.7", 25)
    )
    assertRgp(
        "samePrefix honors non-byte-aligned /20 boundary",
        LanPrefix.samePrefix("192.168.16.1", "192.168.31.254", 20) && !LanPrefix.samePrefix("192.168.16.1", "192.168.32.1", 20)
    )
    assertRgp(
        "samePrefix /32 matches only the exact address",
        LanPrefix.samePrefix("192.168.1.5", "192.168.1.5", 32) && !LanPrefix.samePrefix("192.168.1.5", "192.168.1.6", 32)
    )
    assertRgp(
        "Invalid / 0 / negative prefix lengths fall back to /24",
        LanPrefix.samePrefix("192.168.1.1", "192.168.1.9", 0) &&
            !LanPrefix.samePrefix("192.168.1.1", "192.168.2.9", 0) &&
            LanPrefix.samePrefix("192.168.1.1", "192.168.1.9", -1) &&
            !LanPrefix.samePrefix("192.168.1.1", "192.168.2.9", 33)
    )
    assertRgp(
        "Malformed / non-literal inputs never match",
        !LanPrefix.samePrefix("not-an-ip", "192.168.1.1", 24) &&
            !LanPrefix.samePrefix("", "192.168.1.1", 24) &&
            !LanPrefix.samePrefix("192.168.1", "192.168.1.1", 24) &&
            !LanPrefix.samePrefix("256.1.1.1", "256.1.1.1", 24) &&
            !LanPrefix.samePrefix("192.168.010.1", "192.168.10.1", 24) // leading-zero octal ambiguity rejected
    )
    assertRgp(
        "effectivePrefixLen passes valid lengths through and maps invalid ones to 24",
        LanPrefix.effectivePrefixLen(8) == 8 && LanPrefix.effectivePrefixLen(16) == 16 &&
            LanPrefix.effectivePrefixLen(24) == 24 && LanPrefix.effectivePrefixLen(32) == 32 &&
            LanPrefix.effectivePrefixLen(0) == 24 && LanPrefix.effectivePrefixLen(-1) == 24 &&
            LanPrefix.effectivePrefixLen(33) == 24
    )

    // ---- M-20: generalized gateway inference (network address + 1) ---------------------------
    assertRgp(
        "Gateway inference /24 keeps legacy x.y.z.1 behavior",
        LanPrefix.networkAddressPlusOne("192.168.50.13", 24) == "192.168.50.1",
        LanPrefix.networkAddressPlusOne("192.168.50.13", 24)
    )
    assertRgp(
        "Gateway inference /16 -> x.y.0.1",
        LanPrefix.networkAddressPlusOne("192.168.50.13", 16) == "192.168.0.1",
        LanPrefix.networkAddressPlusOne("192.168.50.13", 16)
    )
    assertRgp(
        "Gateway inference /8 -> x.0.0.1",
        LanPrefix.networkAddressPlusOne("10.200.3.4", 8) == "10.0.0.1",
        LanPrefix.networkAddressPlusOne("10.200.3.4", 8)
    )
    assertRgp(
        "Gateway inference with invalid prefix length falls back to /24",
        LanPrefix.networkAddressPlusOne("192.168.50.13", 0) == "192.168.50.1" &&
            LanPrefix.networkAddressPlusOne("192.168.50.13", 99) == "192.168.50.1"
    )
    assertRgp(
        "Gateway inference on malformed IP yields empty, never garbage",
        LanPrefix.networkAddressPlusOne("boom", 24).isEmpty() && LanPrefix.networkAddressPlusOne("", 16).isEmpty()
    )

    // ---- M-20: persisted /24 store-key format stays backward-compatible ----------------------
    val storedKeys = setOf("subnet_192.168.10", "subnet_192.168.50", "subnet_10.0.0", "subnet_192.169.7", "unrelated_pref")
    assertRgp(
        "/16 lookup merges every stored /24 bucket inside the phone's /16",
        KnownLanDisplayStore.storedSubnetsWithinPrefix(storedKeys, "192.168.10.5", 16) == listOf("192.168.10", "192.168.50"),
        KnownLanDisplayStore.storedSubnetsWithinPrefix(storedKeys, "192.168.10.5", 16).toString()
    )
    assertRgp(
        "/24 lookup stays backward-compatible (own bucket only -> no extra buckets)",
        KnownLanDisplayStore.storedSubnetsWithinPrefix(storedKeys, "192.168.10.5", 24).isEmpty()
    )
    assertRgp(
        "/8 lookup merges all buckets inside 10/8 and skips non-matching keys",
        KnownLanDisplayStore.storedSubnetsWithinPrefix(storedKeys, "10.0.0.5", 8) == listOf("10.0.0"),
        KnownLanDisplayStore.storedSubnetsWithinPrefix(storedKeys, "10.0.0.5", 8).toString()
    )
    assertRgp(
        "Old-format entries load: slash24Prefix keeps producing the persisted key format",
        KnownLanDisplayStore.slash24Prefix("192.168.50.7") == "192.168.50" &&
            KnownLanDisplayStore.slash24Prefix("10.0.0.5") == "10.0.0" &&
            KnownLanDisplayStore.slash24Prefix("300.1.1.1") == null &&
            KnownLanDisplayStore.slash24Prefix("192.168.1") == null
    )

    // ---- M-14 (probe half): RFC 6598 CGNAT range applies only to the phone's own address -----
    assertRgp(
        "CGNAT detects 100.64.0.0/10 (incl. 100.100.* overlays)",
        LanPrefix.isCgnat("100.100.1.5") && LanPrefix.isCgnat("100.64.0.1") && LanPrefix.isCgnat("100.127.255.255")
    )
    assertRgp(
        "CGNAT rejects adjacent ranges and malformed input",
        !LanPrefix.isCgnat("100.63.255.255") && !LanPrefix.isCgnat("100.128.0.1") &&
            !LanPrefix.isCgnat("192.168.1.5") && !LanPrefix.isCgnat("nonsense")
    )

    println(if (rgpFailures == 0) "ROUTER_GUARD G0: ALL PASS" else "ROUTER_GUARD G0: $rgpFailures FAILURE(S)")
    if (rgpFailures > 0) kotlin.system.exitProcess(1)
}
