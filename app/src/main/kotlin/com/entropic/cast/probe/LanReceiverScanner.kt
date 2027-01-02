package com.entropic.cast.probe

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.model.SsdpDevice
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class LanReceiver(
    val hostIp: String,
    val name: String,
    val services: Set<String>,
    val ssdpLocation: String = "",
    val detail: String = "",
    val ports: Set<Int> = emptySet(),
    val airPlayPort: Int = 0,
    val txtAttributes: Map<String, String> = emptyMap(),
    val warningSeverity: WarningSeverity = WarningSeverity.NONE,
    val warningBadge: String = "",
    val warningDetail: String = ""
) {
    val hasWarning: Boolean get() = warningSeverity != WarningSeverity.NONE && warningBadge.isNotBlank()
}

/**
 * Discovers casting and control receivers on the currently connected WLAN
 * using SSDP M-SEARCH + Wi-Fi-pinned Android NsdManager + raw multicast/QU mDNS
 * across AirPlay, RAOP, Google Cast, MS-MICE (_display), Android TV Remote v2,
 * VizioCast, DLNA/UPnP, DIAL, and EntropicSink.
 */
class LanReceiverScanner(
    private val context: Context,
    private val wifiManager: WifiManager,
    private val wifiNetworkProvider: () -> Network? = { null },
    private val knownHostsProvider: () -> List<String> = { emptyList() },
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lan-rx-scan").apply { isDaemon = true }
    }
    private val nsdExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "lan-nsd-cb").apply { isDaemon = true }
    }
    private val scanning = AtomicBoolean(false)
    private val scanGen = AtomicLong(0L)
    @Volatile private var activeStopper: Thread? = null
    @Volatile private var activeNsdCleanup: (() -> Unit)? = null

    fun scan(timeoutMs: Long = 3500L, onResult: (List<LanReceiver>, String) -> Unit) {
        if (!scanning.compareAndSet(false, true)) {
            onResult(emptyList(), "LAN scan already running")
            return
        }
        val myGen = scanGen.incrementAndGet()
        runCatching {
            executor.execute {
                val found = ConcurrentHashMap<String, MutableReceiver>()
                try {
                    val wifiNet = wifiNetworkProvider()
                    val knownHosts = runCatching { knownHostsProvider() }.getOrDefault(emptyList())
                    val nsdDone = runNsdDiscovery(found, timeoutMs, myGen, wifiNet)
                    val ssdp = NetworkDiscovery.discoverSsdp(
                        wifiManager = wifiManager,
                        timeoutMs = 2800, // MX: 2 allows replies up to 2s after send; +800ms transit slack
                        onLog = onLog,
                        wifiNetwork = wifiNet,
                        unicastTargets = knownHosts
                    )
                    for (dev in ssdp) {
                        if (scanGen.get() != myGen) return@execute
                        val ip = dev.sourceIp.trim()
                        if (ip.isEmpty()) continue
                        val entry = found.getOrPut(ip) { MutableReceiver(ip) }
                        if (dev.location.startsWith("http")) {
                            runCatching {
                                val u = URL(dev.location)
                                when {
                                    u.port > 0 -> u.port
                                    u.protocol.equals("https", ignoreCase = true) -> 443
                                    else -> 80
                                }
                            }.getOrNull()?.let { entry.ports += it }
                            if (entry.ssdpLocation.isEmpty()) {
                                entry.ssdpLocation = dev.location
                                // fetchFriendlyName costs up to ~3s per device; on IoT-heavy LANs only
                                // pay it for entries that look like media renderers / known TV stacks
                                // (small LANs under ~10 devices still fetch every name).
                                if (ssdp.size < 10 || looksLikeMediaRenderer(dev)) {
                                    val friendly = fetchFriendlyName(dev.location, wifiNet)
                                    if (friendly.isNotBlank() && entry.name.isBlank()) entry.name = friendly
                                }
                            }
                        }
                        val ssdpLabel = ReceiverLabels.ssdpServiceLabel(dev.st, dev.server)
                        when {
                            ssdpLabel.isNotBlank() -> entry.services += ssdpLabel
                            entry.services.isEmpty() -> entry.services += ReceiverLabels.UPNP
                        }
                        if (entry.detail.isBlank() && dev.server.isNotBlank()) entry.detail = dev.server.take(48)
                    }
                    // Raw mDNS + QU unicast pass catches dynamic AirPlay/Kindlink ports even behind VPN/multicast drops
                    val rawMdns = NetworkDiscovery.discoverMdnsServices(
                        wifiManager = wifiManager,
                        timeoutMs = 1600,
                        onLog = onLog,
                        wifiNetwork = wifiNet,
                        unicastTargets = knownHosts
                    )
                    for (rec in rawMdns) {
                        if (scanGen.get() != myGen) return@execute
                        val ip = rec.hostIp.trim()
                        if (ip.isEmpty()) continue
                        val entry = found.getOrPut(ip) { MutableReceiver(ip) }
                        val label = ReceiverLabels.mdnsServiceLabel(rec.serviceType)
                        entry.services += label
                        if (rec.port > 0) {
                            entry.ports += rec.port
                            if (rec.serviceType == "_airplay._tcp" || (rec.serviceType == "_raop._tcp" && entry.airPlayPort == 0)) {
                                entry.airPlayPort = rec.port
                            }
                        }
                        if (rec.txt.isNotEmpty()) entry.txt.putAll(rec.txt)
                        val candidateName = rec.txt["fn"]?.takeIf { it.isNotBlank() }
                            ?: rec.instanceName.substringAfter('@').takeIf { it.isNotBlank() }
                        if (!candidateName.isNullOrBlank() && entry.name.isBlank()) {
                            entry.name = candidateName
                        }
                    }
                    nsdDone.await(1200L, TimeUnit.MILLISECONDS)
                    if (scanGen.get() != myGen) return@execute
                    val list = found.values
                        .map { it.toImmutable() }
                        .sortedWith(compareBy<LanReceiver> { it.name.lowercase(Locale.ROOT) }.thenBy { it.hostIp })
                    val note = if (list.isEmpty()) "No LAN receivers found on current Wi-Fi"
                    else "${list.size} LAN receiver(s) on current Wi-Fi"
                    log(ProbeLevel.INFO, "LAN_SCAN", note)
                    onResult(list, note)
                } catch (t: Throwable) {
                    if (scanGen.get() != myGen) return@execute
                    log(ProbeLevel.WARN, "LAN_SCAN", "LAN scan error: ${t.message}")
                    onResult(emptyList(), "LAN scan error: ${t.message}")
                } finally {
                    if (scanGen.get() == myGen) scanning.set(false)
                }
            }
        }.onFailure {
            scanning.set(false)
            onResult(emptyList(), "LAN scan unavailable")
        }
    }

    fun shutdown() {
        scanGen.incrementAndGet()
        scanning.set(false)
        activeNsdCleanup?.invoke()
        activeNsdCleanup = null
        activeStopper?.interrupt()
        activeStopper = null
        executor.shutdownNow()
        nsdExecutor.shutdownNow()
    }

    private fun runNsdDiscovery(
        found: ConcurrentHashMap<String, MutableReceiver>,
        timeoutMs: Long,
        myGen: Long,
        wifiNet: Network?
    ): CountDownLatch {
        val done = CountDownLatch(1)
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            done.countDown()
            return done
        }
        val serviceTypes = listOf(
            "_googlecast._tcp." to ReceiverLabels.CAST,
            "_airplay._tcp." to ReceiverLabels.AIRPLAY,
            "_raop._tcp." to ReceiverLabels.RAOP,
            "_display._tcp." to ReceiverLabels.MS_MICE,
            "_androidtvremote2._tcp." to ReceiverLabels.ANDROID_TV,
            "_viziocast._tcp." to ReceiverLabels.VIZIO,
            "_entropicsink._tcp." to ReceiverLabels.ENTROPIC_SINK
        )
        val listeners = ArrayList<NsdManager.DiscoveryListener>()
        val activeInfoCallbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()
        val resolveQueue = ArrayDeque<Pair<NsdServiceInfo, String>>()
        val resolveLock = Any()
        var resolveInFlight = false
        // R8-L19: declared before enqueueResolve so it can guard late registrations against
        // a cleanup that already ran (see the comment inside enqueueResolve).
        val cleaned = AtomicBoolean(false)
        val cleanup = {
            if (cleaned.compareAndSet(false, true)) {
                for (l in listeners) runCatching { nsd.stopServiceDiscovery(l) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    for (cb in activeInfoCallbacks) {
                        runCatching { nsd.unregisterServiceInfoCallback(cb) }
                    }
                    activeInfoCallbacks.clear()
                }
            }
        }

        /**
         * Records a resolved NSD service; returns true ONLY when a valid IPv4 was actually
         * captured (audit H-4): on API 34+ the first `onServiceUpdated` legitimately carries
         * name/type only, and an address-less update must NOT burn the ServiceInfoCallback
         * registration — resolution may complete in a later update.
         */
        fun recordResolved(info: NsdServiceInfo, label: String): Boolean {
            if (scanGen.get() != myGen) return false
            @Suppress("DEPRECATION")
            val legacyIp = info.host?.hostAddress?.trim().orEmpty()
            val ipv4 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                info.hostAddresses.firstOrNull { it is java.net.Inet4Address }?.hostAddress?.trim()
                    ?: info.hostAddresses.firstOrNull()?.hostAddress?.trim()
                    ?: legacyIp
            } else {
                legacyIp
            }
            if (ipv4.isEmpty()) return false
            val entry = found.getOrPut(ipv4) { MutableReceiver(ipv4) }
            entry.services += label
            if (info.port > 0) {
                entry.ports += info.port
                if (label == ReceiverLabels.AIRPLAY || (label == ReceiverLabels.RAOP && entry.airPlayPort == 0)) {
                    entry.airPlayPort = info.port
                }
            }
            runCatching {
                for ((k, rawVal) in info.attributes) {
                    val v = rawVal?.let { String(it, Charsets.UTF_8) } ?: "true"
                    entry.txt[k] = v
                }
            }
            val rawSvcName = info.serviceName.orEmpty().trim()
            val cleanSvcName = rawSvcName.substringAfter('@').ifBlank { rawSvcName }
            val svcName = entry.txt["fn"]?.takeIf { it.isNotBlank() } ?: cleanSvcName
            if (svcName.isNotBlank() && (entry.name.isBlank() || label == ReceiverLabels.CAST || label == ReceiverLabels.ANDROID_TV || label == ReceiverLabels.AIRPLAY)) {
                entry.name = svcName
            }
            if (entry.detail.isBlank()) entry.detail = "${info.serviceType} :${info.port}"
            log(ProbeLevel.OK, "LAN_SCAN", "$label: ${entry.name.ifBlank { ipv4 }} ($ipv4:${info.port})")
            return true
        }

        fun pumpResolveQueue() {
            val next: Pair<NsdServiceInfo, String> = synchronized(resolveLock) {
                if (resolveInFlight || scanGen.get() != myGen || resolveQueue.isEmpty()) return
                resolveInFlight = true
                resolveQueue.removeFirst()
            }
            val (serviceInfo, label) = next
            val started = runCatching {
                @Suppress("DEPRECATION")
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                        log(ProbeLevel.WARN, "LAN_SCAN", "NSD resolve failed for ${info?.serviceName ?: "?"} (err=$errorCode)")
                        synchronized(resolveLock) { resolveInFlight = false }
                        pumpResolveQueue()
                    }

                    override fun onServiceResolved(info: NsdServiceInfo?) {
                        try {
                            if (info != null) recordResolved(info, label)
                        } finally {
                            synchronized(resolveLock) { resolveInFlight = false }
                            pumpResolveQueue()
                        }
                    }
                })
                true
            }.getOrDefault(false)
            if (!started) {
                synchronized(resolveLock) { resolveInFlight = false }
                pumpResolveQueue()
            }
        }

        fun enqueueResolve(serviceInfo: NsdServiceInfo, label: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // R8-L19: a late onServiceFound racing the stopper's one-shot cleanup used to
                // register a ServiceInfoCallback AFTER cleanup had already snapshot-iterated
                // activeInfoCallbacks — the registration (and its mdnsd listener socket)
                // then only ever released on onServiceLost or process death. Guard both
                // sides of the registration: skip if cleanup already ran, and self-unregister
                // if it ran during the registration call itself.
                if (cleaned.get()) return
                val cbRef = arrayOfNulls<NsdManager.ServiceInfoCallback>(1)
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        log(ProbeLevel.WARN, "LAN_SCAN", "NSD info cb failed for ${serviceInfo.serviceName} (err=$errorCode)")
                        // The system auto-unregisters a failed registration; only drop our tracking.
                        if (NsdResolvePolicy.shouldUnregister(hasAddress = false, registrationFailed = true)) {
                            cbRef[0]?.let { activeInfoCallbacks.remove(it) }
                        }
                    }

                    override fun onServiceUpdated(info: NsdServiceInfo) {
                        // Audit H-4: unregister ONLY once a valid IPv4 was actually captured —
                        // an address-less first update (API 34+ name/type-only) must keep the
                        // registration alive so a later update can complete resolution.
                        val captured = recordResolved(info, label)
                        if (NsdResolvePolicy.shouldUnregister(hasAddress = captured)) {
                            cbRef[0]?.let { self ->
                                if (activeInfoCallbacks.remove(self)) {
                                    runCatching { nsd.unregisterServiceInfoCallback(self) }
                                }
                            }
                        }
                    }

                    override fun onServiceLost() {
                        // The advertised service vanished: release the registration slot (a later
                        // re-appearance re-fires onServiceFound and enqueues a fresh registration).
                        if (NsdResolvePolicy.shouldUnregister(hasAddress = false, lost = true)) {
                            cbRef[0]?.let { self ->
                                if (activeInfoCallbacks.remove(self)) {
                                    runCatching { nsd.unregisterServiceInfoCallback(self) }
                                }
                            }
                        }
                    }

                    override fun onServiceInfoCallbackUnregistered() {
                        cbRef[0]?.let { activeInfoCallbacks.remove(it) }
                    }
                }
                cbRef[0] = cb
                activeInfoCallbacks.add(cb)
                val ok = runCatching {
                    nsd.registerServiceInfoCallback(serviceInfo, nsdExecutor, cb)
                    true
                }.getOrDefault(false)
                if (cleaned.get()) {
                    // R8-L19: the one-shot cleanup ran while this registration was being made —
                    // its snapshot iteration missed this callback, so release it here.
                    activeInfoCallbacks.remove(cb)
                    if (ok) runCatching { nsd.unregisterServiceInfoCallback(cb) }
                    return
                }
                if (ok) return
                activeInfoCallbacks.remove(cb)
            }
            synchronized(resolveLock) {
                resolveQueue.addLast(serviceInfo to label)
            }
            pumpResolveQueue()
        }

        activeNsdCleanup = cleanup
        for ((type, label) in serviceTypes) {
            if (scanGen.get() != myGen) break
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String?) {}
                override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    log(ProbeLevel.WARN, "LAN_SCAN", "NSD discovery failed for $serviceType (err=$errorCode)")
                }
                override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                    log(ProbeLevel.WARN, "LAN_SCAN", "NSD stop discovery failed for $serviceType (err=$errorCode)")
                }
                override fun onDiscoveryStopped(serviceType: String?) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                    if (serviceInfo == null || scanGen.get() != myGen) return
                    enqueueResolve(serviceInfo, label)
                }
            }
            val started = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && wifiNet != null) {
                    // Explicitly pin NSD discovery to wlan0 so an active VPN never hides LAN AirPlay/Kindlink
                    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, wifiNet, nsdExecutor, listener)
                } else {
                    nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)
                }
                true
            }.onFailure { err ->
                log(ProbeLevel.WARN, "LAN_SCAN", "NSD discoverServices($type) threw: ${err.message}")
            }.getOrDefault(false)
            if (started) listeners += listener
        }
        if (scanGen.get() != myGen) {
            cleanup()
            done.countDown()
            return done
        }
        val stopper = Thread({
            runCatching { Thread.sleep(timeoutMs) }
            cleanup()
            if (scanGen.get() == myGen) {
                activeNsdCleanup = null
                activeStopper = null
            }
            done.countDown()
        }, "lan-nsd-stop").apply { isDaemon = true }
        activeStopper = stopper
        stopper.start()
        return done
    }

    /** Cheap ST/server/location sniff: does this SSDP entry look like a media renderer or a known TV stack?
     *  Tokens mirror the SSDP classification above (MediaRenderer/AVTransport, DIAL, Roku, webOS, Tizen, VIDAA). */
    private fun looksLikeMediaRenderer(dev: SsdpDevice): Boolean {
        val signals = "${dev.st} ${dev.server} ${dev.location}".lowercase(Locale.ROOT)
        return "mediarenderer" in signals ||
            "avtransport" in signals ||
            "dial-multiscreen" in signals ||
            "roku:ecp" in signals ||
            "webos-second-screen" in signals ||
            "samsung.com" in signals ||
            "vidaa" in signals ||
            "hisense" in signals
    }

    private fun fetchFriendlyName(urlStr: String, wifiNet: Network? = null): String {
        var conn: HttpURLConnection? = null
        return try {
            val c = (ProbeNet.openConnection(wifiNet, URL(urlStr)) as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
                requestMethod = "GET"
            }
            conn = c
            val stream: InputStream? = if (c.responseCode in 200..299) c.inputStream else null
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { r ->
                val buf = CharArray(1024)
                val sb = StringBuilder(1024)
                while (sb.length < 4096) {
                    val n = r.read(buf, 0, minOf(buf.size, 4096 - sb.length))
                    if (n <= 0) break
                    sb.append(buf, 0, n)
                }
                sb.toString()
            }.orEmpty()
            FRIENDLY_NAME_RX.find(body)?.groupValues?.get(1)?.trim()
                ?.replace("&amp;", "&")
                ?.replace("&lt;", "<")
                ?.replace("&gt;", ">")
                ?.replace("&quot;", "\"")
                ?.replace("&apos;", "'")
                .orEmpty()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    private class MutableReceiver(val hostIp: String) {
        @Volatile var name: String = ""
        val services = ConcurrentHashMap.newKeySet<String>()
        val ports = ConcurrentHashMap.newKeySet<Int>()
        val txt = ConcurrentHashMap<String, String>()
        @Volatile var ssdpLocation: String = ""
        @Volatile var detail: String = ""
        @Volatile var airPlayPort: Int = 0

        fun toImmutable(): LanReceiver {
            val svcSet = services.toSortedSet()
            val txtMap = txt.toMap()
            val warn = WireMicroKernels.classifyEarlyMdnsWarning(svcSet, txtMap)
            return LanReceiver(
                hostIp = hostIp,
                name = name.ifBlank { hostIp },
                services = svcSet,
                ssdpLocation = ssdpLocation,
                detail = detail,
                ports = ports.toSortedSet(),
                airPlayPort = airPlayPort,
                txtAttributes = txtMap,
                warningSeverity = warn.severity,
                warningBadge = warn.badge,
                warningDetail = warn.detail
            )
        }
    }

    companion object {
        private val FRIENDLY_NAME_RX = Regex("<(?:[\\w.-]+:)?friendlyName(?:\\s[^>]*)?>([^<]+)</(?:[\\w.-]+:)?friendlyName>", RegexOption.IGNORE_CASE)
    }
}
