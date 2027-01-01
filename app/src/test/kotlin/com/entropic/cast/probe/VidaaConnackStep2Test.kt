package com.entropic.cast.probe

/**
 * Plain-JVM G0 gate for audit Low-22: the VIDAA :36669 TLS-leg early return is gone, so
 * plain-TCP Step 2 ALWAYS runs before any verdict. The pure combiner
 * (resolveVidaaTlsConnackState) encodes the documented precedence: plain TCP always
 * wins; a TLS-broker CONNACK verdict applies only when the plain leg produced nothing
 * usable; an mTLS verdict still requires the plain leg to be dead as well.
 */
private var vidaaFailures = 0

private fun assertVidaa(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { vidaaFailures++; println("FAIL  $name  $detail") }
}

fun main() {
    assertVidaa(
        "Plain TCP OPEN_PLAIN always beats a TLS CONNACK (pre-2022 broker reset TLS)",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.OPEN_TLS, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.OPEN_PLAIN) == VidaaMqttState.OPEN_PLAIN
    )
    assertVidaa(
        "TLS CONNACK rc=0 is used when the plain leg found nothing (OPEN_TLS)",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.OPEN_TLS, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.OPEN_TLS
    )
    assertVidaa(
        "TLS CONNACK rc=4/5 verdict (AUTH_REJECTED) applies when plain found nothing",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.AUTH_REJECTED, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.AUTH_REJECTED
    )
    assertVidaa(
        "Plain AUTH_REJECTED stays definitive even against a TLS CONNACK",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.OPEN_TLS, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.AUTH_REJECTED) == VidaaMqttState.AUTH_REJECTED
    )
    assertVidaa(
        "TLS CONNACK collapsing to UNREACHABLE (rc 1-3) with dead plain leg resolves UNREACHABLE, never mTLS",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.UNREACHABLE, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.UNREACHABLE
    )
    assertVidaa(
        "No TLS CONNACK + explicit mTLS alert + dead plain leg still resolves MTLS_CERT_REQUIRED",
        WireMicroKernels.resolveVidaaTlsConnackState(null, sawTlsError = true, sawExplicitMtlsAlert = true, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.MTLS_CERT_REQUIRED
    )
    assertVidaa(
        "TLS close/reset without an explicit cert alert + dead plain leg still resolves MTLS_CERT_REQUIRED",
        WireMicroKernels.resolveVidaaTlsConnackState(null, sawTlsError = true, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.MTLS_CERT_REQUIRED
    )
    assertVidaa(
        "Closed port (no TLS handshake reached, plain dead) resolves UNREACHABLE",
        WireMicroKernels.resolveVidaaTlsConnackState(null, sawTlsError = false, sawExplicitMtlsAlert = false, plainTcpState = VidaaMqttState.UNREACHABLE) == VidaaMqttState.UNREACHABLE
    )
    assertVidaa(
        "mTLS alert is NOT reported while a plain-TCP launchable path exists (legacy combiner invariant preserved)",
        WireMicroKernels.resolveVidaaTlsConnackState(VidaaMqttState.OPEN_TLS, sawTlsError = true, sawExplicitMtlsAlert = true, plainTcpState = VidaaMqttState.OPEN_PLAIN) == VidaaMqttState.OPEN_PLAIN
    )

    println(if (vidaaFailures == 0) "VIDAA_STEP2_ORDER G0: ALL PASS" else "VIDAA_STEP2_ORDER G0: $vidaaFailures FAILURE(S)")
    if (vidaaFailures > 0) kotlin.system.exitProcess(1)
}
