package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Pure-Kotlin Roku External Control Protocol (ECP, HTTP port 8060) launcher for
 * all 2015–2026 Roku TVs (TCL, Hisense, Sharp, Onn) and Roku streaming sticks/boxes.
 *
 * Inspects installed channels via `GET /query/apps` and deep-links live HLS streams to:
 *  - `782875` (Media Assistant — Roku Store open-source Play-on-Roku replacement)
 *  - `883989` (Mass TV)
 *  - `15985`  (Legacy built-in Play on Roku on Roku OS < 11.5)
 */
object RokuEcpLauncher {
    const val ECP_PORT: Int = 8060

        /** R6: bounded /query/apps body read (a real channel list is a few KB). */
        private const val MAX_APP_LIST_BYTES = 64 * 1024
    val KNOWN_MEDIA_CHANNELS = listOf("782875", "883989", "15985")

    data class RokuApp(val id: String, val name: String)
    data class RokuLaunchResult(val ok: Boolean, val channelId: String, val detail: String)

    /** Parses `<app id="782875" ...>Media Assistant</app>` entries from `/query/apps` XML. */
    fun parseInstalledAppsXml(xml: String): List<RokuApp> {
        val out = ArrayList<RokuApp>()
        for (m in APP_XML_RX.findAll(xml)) {
            val id = m.groupValues[1].trim()
            val name = m.groupValues[2].trim()
            if (id.isNotEmpty()) out += RokuApp(id, name)
        }
        return out
    }

    /** Selects the best installed media-deeplink channel ID, honoring custom IDs before falling back to `15985` (legacy Play on Roku). */
    fun pickBestChannelId(installedIds: List<String>): String {
        for (preferred in KNOWN_MEDIA_CHANNELS) {
            if (preferred in installedIds) return preferred
        }
        installedIds.firstOrNull { it.isNotBlank() }?.let { return it }
        return "15985"
    }

    /**
     * Queries `GET http://<host>:8060/query/apps` and returns installed channel IDs matching
     * known cast receivers. R3-M11: [wifiNetwork] binds the fetch to the Wi-Fi network when
     * provided (H-3 discipline) — the W2 probe calls this right next to the already-bound
     * device-info fetch, so an unbound channel query would time out through a VPN tunnel
     * exactly when the bound fetches succeed, yielding a false "Roku locked" badge.
     */
    fun queryMediaChannels(host: String, port: Int = ECP_PORT, wifiNetwork: android.net.Network? = null): List<String> = runCatching {
        val conn = (com.entropic.cast.probe.ProbeNet.openConnection(
            wifiNetwork, URL("http://${com.entropic.cast.probe.NetworkDiscovery.hostHeader(host, port)}/query/apps")
        ) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2_000
            readTimeout = 2_000
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching emptyList()
            // R6: bound the channel-list body like every other probe fetch (readBoundedUtf8
            // discipline) — a hostile/broken LAN device answering /query/apps with an
            // endless fast stream used to land tens of MB in a probe-thread string before
            // the 2s read timeout fired. A real channel list is a few KB.
            val xml = conn.inputStream.use { ins ->
                val buf = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(4096)
                var total = 0
                while (total < MAX_APP_LIST_BYTES) {
                    val n = ins.read(chunk, 0, minOf(chunk.size, MAX_APP_LIST_BYTES - total))
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                    total += n
                }
                buf.toString("UTF-8")
            }
            val ids = parseInstalledAppsXml(xml).map { it.id }.toSet()
            KNOWN_MEDIA_CHANNELS.filter { it in ids }
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(emptyList())

    /** Builds the Roku ECP deep-link URL for launching a live HLS stream. */
    fun buildDeeplinkUrl(host: String, port: Int, channelId: String, streamUrl: String): String {
        val encoded = URLEncoder.encode(streamUrl, "UTF-8")
        val authority = com.entropic.cast.probe.NetworkDiscovery.hostHeader(host, port)
        return if (channelId == "15985") {
            "http://$authority/input/15985?t=v&u=$encoded&videoFormat=hls&videoName=EntropicCast"
        } else {
            "http://$authority/launch/$channelId?t=v&u=$encoded&videoFormat=hls&videoName=EntropicCast"
        }
    }

    fun launchStream(
        host: String,
        streamUrl: String,
        preferredChannelIds: List<String> = emptyList(),
        port: Int = ECP_PORT,
        onLog: (ProbeLogEntry) -> Unit,
        // R4-10: binds the launch POST (and the fallback channel query) to the Wi-Fi
        // network when provided — the same H-3 discipline queryMediaChannels gained
        // in R3-M11. The launch lane previously rode the process bind, which fails
        // silently when no network is resolvable; the cast then goes out through a
        // VPN tunnel or dies with no badge explaining why.
        wifiNetwork: android.net.Network? = null
    ): RokuLaunchResult {
        val connId = SessionTimeline.nextConnId()
        val liveChannels = if (preferredChannelIds.isNotEmpty()) preferredChannelIds else queryMediaChannels(host, port, wifiNetwork)
        val channelId = pickBestChannelId(liveChannels)
        val url = buildDeeplinkUrl(host, port, channelId, streamUrl)
        return try {
            val conn = (com.entropic.cast.probe.ProbeNet.openConnection(
                wifiNetwork, URL(url)
            ) as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3_500
                readTimeout = 3_500
                setFixedLengthStreamingMode(0)
            }
            val code = try {
                conn.outputStream.close()
                conn.responseCode
            } finally {
                conn.disconnect()
            }
            if (code in 200..299) {
                SessionTimeline.tx("ROKU_ECP", "POST $url -> HTTP $code", connId)
                val msg = "Roku ECP launched channel $channelId -> $streamUrl (HTTP $code)"
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.OK, "ROKU_ECP", msg))
                RokuLaunchResult(true, channelId, msg)
            } else {
                val msg = "Roku ECP channel $channelId rejected stream (HTTP $code — install free Media Assistant channel or enable AirPlay on Roku)"
                SessionTimeline.state("ROKU_ECP", msg, connId)
                onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.WARN, "ROKU_ECP", msg))
                RokuLaunchResult(false, channelId, msg)
            }
        } catch (t: Throwable) {
            val msg = "Roku ECP launch error: ${t.message}"
            SessionTimeline.err("ROKU_ECP", msg, t, connId)
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.FAIL, "ROKU_ECP", msg))
            RokuLaunchResult(false, channelId, msg)
        }
    }

    fun sendHomeExit(host: String, port: Int = ECP_PORT, onLog: (ProbeLogEntry) -> Unit, wifiNetwork: android.net.Network? = null) {
        runCatching {
            // R4-10: bound Home exit, same as the launch POST above.
            val conn = (com.entropic.cast.probe.ProbeNet.openConnection(
                wifiNetwork, URL("http://${com.entropic.cast.probe.NetworkDiscovery.hostHeader(host, port)}/keypress/Home")
            ) as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2_000
                readTimeout = 2_000
                setFixedLengthStreamingMode(0)
            }
            try {
                conn.outputStream.close()
                conn.responseCode
            } finally {
                conn.disconnect()
            }
            onLog(ProbeLogEntry(System.currentTimeMillis(), ProbeLevel.INFO, "ROKU_ECP", "Sent Home keypress to Roku"))
        }
    }

    private val APP_XML_RX = Regex("""<app\s+[^>]*id=["']([^"']+)["'][^>]*>([^<]*)</app>""", RegexOption.IGNORE_CASE)
}
