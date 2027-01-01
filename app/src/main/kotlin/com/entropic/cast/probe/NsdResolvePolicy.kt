package com.entropic.cast.probe

/**
 * Pure decision policy for unregistering an `NsdManager.ServiceInfoCallback`
 * (audit H-4).
 *
 * `onServiceUpdated` used to unregister the callback unconditionally — but on API 34+
 * the first update legitimately arrives carrying name/type only, with the host address
 * completing in a LATER update (the documented reason the callback fires multiple
 * times). Burning the registration on the address-less update silently dropped devices
 * on multicast-filtered networks — the exact case the NSD path exists for.
 *
 * The callback must stay registered until it actually captured a usable IPv4 address,
 * and be released on service loss, registration failure, or scan stop.
 */
object NsdResolvePolicy {

    /**
     * @param hasAddress a valid host address was captured from the service update
     * @param lost the service was lost (nothing worth waiting for can arrive anymore)
     * @param registrationFailed the callback registration failed (the system
     *        auto-unregisters; the caller only drops it from its own tracking list)
     * @return true when the callback should be unregistered / dropped from tracking
     */
    fun shouldUnregister(
        hasAddress: Boolean,
        lost: Boolean = false,
        registrationFailed: Boolean = false
    ): Boolean = lost || registrationFailed || hasAddress
}
