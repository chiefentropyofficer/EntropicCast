package com.entropic.cast.stream

import com.entropic.cast.diag.DlnaMonitor
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.util.concurrent.ExecutorService

/**
 * DLNA/UPnP AVTransport cast controller (SetAVTransportURI, Play, Stop, DIDL metadata).
 * Extracted from TestStreamServer (Spec v5 D7) for modularity and readability (aiming for ~500 lines as a guideline, not a hard limit).
 */
class DlnaControl(
    private val executor: ExecutorService,
    private val isServerRunning: () -> Boolean,
    private val ensureServerRunning: () -> Unit,
    private val getLocalPort: () -> Int,
    private val getLocalIpForTarget: (String) -> String,
    private val hls: HlsStreamProducer,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val dlnaMonitor = DlnaMonitor(onLog)
    private val dlnaGen = java.util.concurrent.atomic.AtomicLong(0L)

    fun stopMonitoring() {
        dlnaGen.incrementAndGet()
        dlnaMonitor.stopMonitoring()
    }

    fun shutdown() {
        dlnaGen.incrementAndGet()
        dlnaMonitor.shutdown()
    }

    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099, controlUrlOverride: String? = null) {
        dlnaGen.incrementAndGet()
        dlnaMonitor.stopMonitoring()
        val ctrlUrl = controlUrlOverride?.takeIf { it.isNotBlank() } ?: "http://$targetHost:$targetPort/AVTransport/control"
        Thread({
            dlnaMonitor.postSoapLogged(
                ctrlUrl,
                "urn:schemas-upnp-org:service:AVTransport:1#Stop",
                STOP_SOAP,
                "Stop"
            )
        }, "dlna-stop-soap").apply { isDaemon = true; start() }
    }

    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "hls",
        controlUrlOverride: String? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        val myGen = dlnaGen.incrementAndGet()
        val isMine = { dlnaGen.get() == myGen && isServerRunning() }
        runCatching {
            executor.execute {
                val connId = SessionTimeline.nextConnId()
                if (dlnaGen.get() != myGen) {
                    onDone(false, "Superseded by newer DLNA session")
                    return@execute
                }
                val phoneIp = getLocalIpForTarget(targetHost)
                if (phoneIp.isBlank()) {
                    log(ProbeLevel.FAIL, "DLNA_CAST", "Could not determine local phone IP on Wi-Fi link")
                    onDone(false, "No local IP")
                    return@execute
                }
                log(ProbeLevel.INFO, "DLNA_CAST", "URL host $phoneIp picked for target subnet $targetHost")
                ensureServerRunning()
                if (!isMine()) {
                    onDone(false, "Stream server failed to start or superseded")
                    return@execute
                }
                if (mode == "hls") {
                    hls.ensureStarted()
                    hls.waitForLiveStartWindow()
                    if (!isMine()) {
                        onDone(false, "Cast stopped during HLS warm-up")
                        return@execute
                    }
                }

                val tsProfile = if (mode == MuxProfile.MPEG_TS.modeKey) MuxProfile.MPEG_TS else null
                val path = when {
                    mode == "hls" -> "/live.m3u8"
                    tsProfile != null -> tsProfile.streamPath
                    else -> "/photo.jpg"
                }
                val mime = when {
                    mode == "hls" -> "application/vnd.apple.mpegurl"
                    tsProfile != null -> "video/mp2t"
                    else -> "image/jpeg"
                }
                val itemClass = if (mode == "photo") "object.item.imageItem.photo" else "object.item.videoItem"
                val dlnaProfile = when {
                    tsProfile != null -> tsProfile.didlProtocolInfo()
                    mode == "photo" -> "http-get:*:$mime:DLNA.ORG_PN=JPEG_LARGE;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
                    else -> "http-get:*:$mime:DLNA.ORG_PN=AVC_TS_MP_HD_AAC_MULT5;DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01500000000000000000000000000000"
                }
                val resExtraAttrs = tsProfile?.didlResSizeAndDurationAttrs().orEmpty()
                val port = getLocalPort()
                val streamUrl = "http://$phoneIp:$port$path"
                val ctrlUrl = controlUrlOverride?.takeIf { it.isNotBlank() } ?: "http://$targetHost:$targetPort/AVTransport/control"

                log(ProbeLevel.STEP, "DLNA_CAST", "Initiating DLNA test cast (mode=$mode) -> $ctrlUrl ($streamUrl)")
                val didl = """&lt;DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"&gt;&lt;item id="entropic_1" parentID="0" restricted="1"&gt;&lt;dc:title&gt;EntropicCast Live&lt;/dc:title&gt;&lt;upnp:class&gt;$itemClass&lt;/upnp:class&gt;&lt;res protocolInfo="$dlnaProfile"$resExtraAttrs&gt;$streamUrl&lt;/res&gt;&lt;/item&gt;&lt;/DIDL-Lite&gt;"""

                val setUriSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><CurrentURI>$streamUrl</CurrentURI><CurrentURIMetaData>$didl</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>"""
                var uriOk = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                    setUriSoap,
                    "SetAVTransportURI",
                    connId
                ).ok
                var uriAttempt = 1
                while (!uriOk && uriAttempt < 3) {
                    if (!isMine()) {
                        onDone(false, "SetAVTransportURI aborted - superseded")
                        return@execute
                    }
                    log(ProbeLevel.WARN, "SOAP", "SetAVTransportURI attempt $uriAttempt failed - receiver busy? retry ${uriAttempt + 1}/3 in 5s")
                    runCatching { Thread.sleep(5000) }
                    if (!isMine()) {
                        onDone(false, "SetAVTransportURI aborted - cast stopped while retrying")
                        return@execute
                    }
                    uriOk = dlnaMonitor.postSoapLogged(
                        ctrlUrl,
                        "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI",
                        setUriSoap,
                        "SetAVTransportURI",
                        connId
                    ).ok
                    uriAttempt++
                }
                if (!uriOk) {
                    onDone(false, "SetAVTransportURI failed after $uriAttempt attempt(s) - receiver may still be tearing down; wait a minute")
                    return@execute
                }
                runCatching { Thread.sleep(300) }
                if (!isMine()) {
                    onDone(false, "Play aborted - cast stopped")
                    return@execute
                }
                val playSoap = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID><Speed>1</Speed></u:Play></s:Body></s:Envelope>"""
                val okPlay = dlnaMonitor.postSoapLogged(
                    ctrlUrl,
                    "urn:schemas-upnp-org:service:AVTransport:1#Play",
                    playSoap,
                    "Play",
                    connId
                ).ok
                if (okPlay && isMine()) dlnaMonitor.startMonitoring(targetHost, targetPort, phoneIp, connId, ctrlUrl)
                onDone(okPlay, if (okPlay) "DLNA Cast active ($mode)" else "Play command rejected")
            }
        }.onFailure { t ->
            onDone(false, "DLNA executor unavailable: ${t.message}")
        }
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private const val STOP_SOAP = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:Stop xmlns:u="urn:schemas-upnp-org:service:AVTransport:1"><InstanceID>0</InstanceID></u:Stop></s:Body></s:Envelope>"""
    }
}
