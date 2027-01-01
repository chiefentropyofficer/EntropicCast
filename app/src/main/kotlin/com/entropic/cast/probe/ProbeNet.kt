package com.entropic.cast.probe

import android.net.Network
import java.net.Socket
import java.net.URL
import java.net.URLConnection

/**
 * Central Wi-Fi `Network` pinning helper for every probe socket and HTTP fetch (audit H-3).
 *
 * The port sweep already bound its sockets to the Wi-Fi `Network`, but the W1/W2
 * enrichers and every `HttpURLConnection` fetch used the default route — so while a VPN
 * was active before the process bind settled, the sweep reported ports OPEN while the
 * unbound enrichers timed out through the tunnel (`castAvailableApps` empty,
 * `vidaaMqttState=UNREACHABLE`, `tizenInfo` blank) and the layer mis-badged exactly the
 * VPN scenario it exists to classify.
 *
 * A null [Network] is a normal pre-callback skip and is a transparent no-op / default-route
 * fallback (JVM-tested in `ProbeNetTest`); non-null bind paths are compile- and
 * device-verified against the real API-36 android.jar (`Network.bindSocket` /
 * `Network.openConnection`, both available since API 21).
 */
object ProbeNet {

    /**
     * Binds [socket] to [network] so the probe cannot silently route through a VPN tunnel.
     * Must be called BEFORE `Socket.connect` (binding a connected socket is undefined).
     * Bind failures propagate to the caller: a probe that cannot pin to Wi-Fi must fail
     * honestly, not quietly fall back to the (possibly VPN) default route.
     */
    fun bindTo(network: Network?, socket: Socket) {
        if (network != null) network.bindSocket(socket)
    }

    /**
     * Opens [url] through [network] (Wi-Fi) or through the default route when [network]
     * is null. Callers cast to `HttpURLConnection` exactly as before.
     */
    fun openConnection(network: Network?, url: URL): URLConnection =
        network?.openConnection(url) ?: url.openConnection()
}
