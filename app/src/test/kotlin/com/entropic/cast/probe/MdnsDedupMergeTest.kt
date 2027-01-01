package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit Low-23: the mDNS dedup key excludes the port, so the
 * PTR-only (port 0) -> SRV (port N) upgrade merge branch is actually reachable — the
 * old key included the port and produced one duplicate row per service.
 */
private var mdnsFailures = 0

private fun assertMdns(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { mdnsFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    val ptrOnly = MdnsServiceRecord(
        hostIp = "192.168.1.42",
        serviceType = "_airplay._tcp",
        instanceName = "Living Room",
        port = 0,
        txt = emptyMap(),
        rawLine = "192.168.1.42 [_airplay._tcp] Living Room"
    )
    val srvFull = MdnsServiceRecord(
        hostIp = "192.168.1.42",
        serviceType = "_airplay._tcp",
        instanceName = "Living Room",
        port = 7100,
        txt = mapOf("et" to "0,1"),
        rawLine = "192.168.1.42:7100 [_airplay._tcp] Living Room | et=0,1"
    )

    // The dedup key ignores the port: PTR-only and SRV records share ONE key.
    assertMdns(
        "Dedup key excludes the port (PTR-only and SRV records share a key)",
        NetworkDiscovery.mdnsDedupKey(ptrOnly) == NetworkDiscovery.mdnsDedupKey(srvFull),
        "${NetworkDiscovery.mdnsDedupKey(ptrOnly)} vs ${NetworkDiscovery.mdnsDedupKey(srvFull)}"
    )
    assertMdns(
        "Dedup key still separates distinct hosts / types / instances",
        NetworkDiscovery.mdnsDedupKey(ptrOnly) != NetworkDiscovery.mdnsDedupKey(srvFull.copy(hostIp = "192.168.1.43")) &&
            NetworkDiscovery.mdnsDedupKey(ptrOnly) != NetworkDiscovery.mdnsDedupKey(srvFull.copy(serviceType = "_raop._tcp")) &&
            NetworkDiscovery.mdnsDedupKey(ptrOnly) != NetworkDiscovery.mdnsDedupKey(srvFull.copy(instanceName = "Bedroom"))
    )

    // The previously-unreachable merge branch: port-0 record upgraded by a later port-N record.
    val merged = NetworkDiscovery.mergeMdnsRecord(ptrOnly, srvFull)
    assertMdns(
        "Port-0 PTR record is upgraded (not duplicated) by a later port-N SRV record",
        merged != null && merged.port == 7100 && merged.txt["et"] == "0,1" && merged.hostIp == "192.168.1.42",
        "$merged"
    )

    // New record -> returned verbatim (insert path).
    assertMdns(
        "First record for a key inserts verbatim",
        NetworkDiscovery.mergeMdnsRecord(null, srvFull) === srvFull
    )

    // A later record that adds nothing -> null (existing record kept, no duplicate row logged).
    val noop = NetworkDiscovery.mergeMdnsRecord(merged, ptrOnly)
    assertMdns(
        "Later PTR-only record adding nothing keeps the stored SRV record",
        noop == null,
        "$noop"
    )

    // TXT growth still merges (the old condition preserved).
    val txtMore = srvFull.copy(port = 7100, txt = mapOf("et" to "0,1", "features" to "0x5A7FFF7,0x1E", "flags" to "0x4"))
    val txtMerged = NetworkDiscovery.mergeMdnsRecord(merged, txtMore)
    assertMdns(
        "A later record with a bigger TXT set merges its entries",
        txtMerged != null && txtMerged.port == 7100 && txtMerged.txt.size == 3,
        "$txtMerged"
    )

    // R6: a later record with a DIFFERENT port but no new TXT data REFRESHES the stored
    // port — a dynamic-port receiver that restarted on a new port (unchanged TXT key
    // count) must not leave the chooser and stored display row pointing at the dead
    // port until the deep probe corrects it.
    val portClashNoData = NetworkDiscovery.mergeMdnsRecord(txtMerged, txtMore.copy(port = 49999))
    assertMdns(
        "A later record with a different port but no new TXT data refreshes the stored port",
        portClashNoData != null && portClashNoData.port == 49999,
        "$portClashNoData"
    )

    // When TXT growth DOES trigger a merge, the merged record carries the newer SRV port
    // (the original mergedPort rule, preserved).
    val moved = NetworkDiscovery.mergeMdnsRecord(
        txtMerged,
        txtMore.copy(port = 49999, txt = txtMore.txt + ("srcv" to "770.17"))
    )
    assertMdns(
        "A TXT-growing later record carries its newer SRV port into the merge",
        moved != null && moved.port == 49999 && moved.txt["srcv"] == "770.17",
        "$moved"
    )

    println(if (mdnsFailures == 0) "MDNS_DEDUP_MERGE G0: ALL PASS" else "MDNS_DEDUP_MERGE G0: $mdnsFailures FAILURE(S)")
    if (mdnsFailures > 0) kotlin.system.exitProcess(1)
}
