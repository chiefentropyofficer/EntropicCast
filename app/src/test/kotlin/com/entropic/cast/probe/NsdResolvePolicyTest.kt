package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit H-4 (NsdResolvePolicy): the NSD ServiceInfoCallback must
 * be unregistered ONLY once a valid IPv4 was actually captured — an address-less first
 * update (API 34+ legitimately fires name/type-only first, with resolution completing in
 * a later update) must NOT burn the registration — plus on service loss and on
 * registration failure.
 */
private var nsdFailures = 0

private fun assertNsd(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { nsdFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    assertNsd(
        "Update with a captured IPv4 address unregisters the callback",
        NsdResolvePolicy.shouldUnregister(hasAddress = true)
    )
    assertNsd(
        "Address-less first update (API 34+ name/type-only) keeps the registration alive",
        !NsdResolvePolicy.shouldUnregister(hasAddress = false)
    )
    assertNsd(
        "Service lost releases the registration even without an address",
        NsdResolvePolicy.shouldUnregister(hasAddress = false, lost = true)
    )
    assertNsd(
        "Registration failure drops the callback from tracking",
        NsdResolvePolicy.shouldUnregister(hasAddress = false, registrationFailed = true)
    )
    assertNsd(
        "Either lost or registration failure suffices (both flags together still unregister)",
        NsdResolvePolicy.shouldUnregister(hasAddress = false, lost = true, registrationFailed = true)
    )
    assertNsd(
        "Captured address wins even if loss races the final update",
        NsdResolvePolicy.shouldUnregister(hasAddress = true, lost = true)
    )

    println(if (nsdFailures == 0) "NSD_RESOLVE G0: ALL PASS" else "NSD_RESOLVE G0: $nsdFailures FAILURE(S)")
    if (nsdFailures > 0) kotlin.system.exitProcess(1)
}
